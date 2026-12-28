package in.finezza.los_automation.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JacksonSerializable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@RestController
public class MainController {

    private static final Logger log = LoggerFactory.getLogger(MainController.class);

    // Shared by all loans
    private final RestClient client;

    private static final List<String> REQUIRED_VALUES = List.of(
            "loanProductId", "mobileNumber", "panNo", "aadhaarNo");
    private static final List<String> REQUIRED_SECTIONS = List.of(
            "enquiry", "consent", "company", "companyAddress", "companyBankDetails",
            "contactAddress", "contactBankDetails", "creditLimitRequest", "proposal");

    private static final List<String> CALLBACK_ORDER = List.of(
            "converted",
            "ready for analysis",
            "ready for proposal",
            "proposal created",
            "sent to client",
            "document generation",
            "document verification",
            "ready for disbursement"
    );

    // Everything that belongs to one loan. Each loan has its own worker, so its callbacks
    // run one at a time while other loans carry on in parallel.
    private static class Loan {
        final JsonNode data;
        final String loanProductId;
        final String mobileNumber;
        final String panNo;
        final String aadhaarNo;
        final String enquiryId;

        // Known once the "converted" phase runs
        String appId;
        String contactId;
        String companyId;

        final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        final Map<String, JsonNode> savedCallbacks = new HashMap<>();
        int nextStep = 0;

        Loan(JsonNode data, String enquiryId){
            this.data = data;
            this.enquiryId = enquiryId;
            loanProductId = data.get("loanProductId").asString();
            mobileNumber = data.get("mobileNumber").asString();
            panNo = data.get("panNo").asString();
            aadhaarNo = data.get("aadhaarNo").asString();
        }

        // A copy of one section of the /init request
        ObjectNode section(String name){
            return MainController.section(data, name);
        }
    }

    // "converted" carries the enquiry id, every later callback carries the application id
    private final Map<String, Loan> loansByEnquiryId = new ConcurrentHashMap<>();
    private final Map<String, Loan> loansByAppId = new ConcurrentHashMap<>();

    public MainController(@Value("${los.base-url}") String baseUrl,
                          @Value("${los.username}") String username,
                          @Value("${los.PASSWORD}") String PASSWORD){
        RestClient loginClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestInterceptor((request, body, execution) -> {
                    long start = System.currentTimeMillis();
                    var response = execution.execute(request, body);
                    log.info("LOS {} {} -> {} ({} ms)", request.getMethod(), request.getURI().getPath(),
                            response.getStatusCode().value(), System.currentTimeMillis() - start);
                    return response;
                })
                .build();

        // Login
        JsonNode node = loginClient.post()
                .uri("/login")
                .body(Map.of(
                        "username", username,
                        "PASSWORD", PASSWORD,
                        "productValue", 32
                )).retrieve()
                .body(JsonNode.class);
        String token = node.get("token").asString();
        client = loginClient.mutate()
                .defaultHeaders(headers -> headers.setBearerAuth(token))
                .build();
        log.info("logged in to LOS");

    }

    @PostMapping("/init")
    public ResponseEntity<String> init(@RequestBody JsonNode request){

        List<String> missing = new ArrayList<>();
        for (String name : REQUIRED_VALUES) {
            if (request.path(name).asString("").isBlank()) missing.add(name);
        }
        for (String name : REQUIRED_SECTIONS) {
            if (!request.path(name).isObject()) missing.add(name);
        }
        if (!missing.isEmpty()) {
            log.warn("init rejected, missing: {}", missing);
            return ResponseEntity.badRequest().body("missing in request: " + String.join(", ", missing));
        }

        String loanProductId = request.get("loanProductId").asString();
        log.info("init-start: enquiry & concents, loanProductId={}", loanProductId);

        String mobileNumber = request.get("mobileNumber").asString();

        ObjectNode enquiryBody = section(request, "enquiry");
        enquiryBody.put("mobileNumber", mobileNumber);
        enquiryBody.put("pan_no", request.get("panNo").asString());
        enquiryBody.put("aadhaar_no", request.get("aadhaarNo").asString());

        // Enquiry
        JsonNode enquiryRes = client.put()
                .uri("/api/enquiry")
                .body(enquiryBody)
                .retrieve()
                .body(JsonNode.class);

        String enquiryId = enquiryRes.get("dataStore").get("_id").asString();
        log.info("enquiry created, enquiryId={}", enquiryId);

        // Consent

        ObjectNode consent = section(request, "consent");
        consent.put("mobile", mobileNumber);
        consent.put("consentAuth", "Bureau Consent");

        var c1Res = client.put()
                .uri("/api/enquiry/{enquiry_id}/consent", enquiryId)
                .body(Map.of("consent", consent))
                .retrieve()
                .body(JsonNode.class);

        consent.put("consentAuth", "KYC Consent");

        var c2Res = client.put()
                .uri("/api/enquiry/{enquiry_id}/consent", enquiryId)
                .body(Map.of("consent", consent))
                .retrieve()
                .body(String.class);

        consent.put("consentAuth", "Data Sharing");

        var c3Res = client.put()
                .uri("/api/enquiry/{enquiry_id}/consent", enquiryId)
                .body(Map.of("consent", consent))
                .retrieve()
                .body(String.class);

        log.info("3 consents added, enquiryId={}", enquiryId);

        // Must be registered before converting, the callback can arrive before the call returns
        loansByEnquiryId.put(enquiryId, new Loan(request, enquiryId));

        client.post()
                .uri("/api/custom/enquiry/{enquiry_id}/convert", enquiryId)
                .retrieve()
                .toBodilessEntity();

        log.info("init-end: enquiry & concents, waiting for \"converted\", enquiryId={}", enquiryId);

        return ResponseEntity.ok("success");
    }

    // A copy of one section of the /init request
    private static ObjectNode section(JsonNode data, String name){
        return (ObjectNode) data.get(name).deepCopy();
    }


    @PostMapping("/callbackCheck")
    public String callbackCheck(@RequestBody JsonNode callback){
        String status = callback.path("status").asString("").trim().toLowerCase();
        String parentId = callback.path("parentObjectId").asString("");
        log.info("callback received: {}, parentObjectId={}", status, parentId);

        if (!CALLBACK_ORDER.contains(status)) {
            log.warn("no phase mapped for status '{}', ignoring callback: {}", status, callback);
            return "accepted";
        }

        Loan loan = (status.equals("converted") ? loansByEnquiryId : loansByAppId).get(parentId);
        if (loan == null) {
            log.warn("no loan found for '{}' with parentObjectId={}, ignoring callback", status, parentId);
            return "accepted";
        }
        if (status.equals("converted")) {
            String appId = callback.path("objectId").asString("");
            if (!appId.isBlank()) loansByAppId.put(appId, loan);
        }

        loan.worker.submit(() -> handle(loan, status, callback));
        return "accepted";
    }

    // Saves the callback, then runs every phase of this loan whose turn has come
    private void handle(Loan loan, String status, JsonNode callback){
        String id = loan.enquiryId;

        if (CALLBACK_ORDER.indexOf(status) < loan.nextStep) {
            // Sent again: rerun only this phase, the sequence stays where it is
            try {
                log.info("[enquiry {}] phase re-triggered: {}", id, status);
                runPhase(loan, status, callback);
                log.info("[enquiry {}] re-triggered phase finished: {}", id, status);
            } catch (Exception e) {
                log.error("[enquiry {}] re-triggered phase failed: {}, send this callback again to retry", id, status, e);
            }
            return;
        }
        loan.savedCallbacks.put(status, callback);

        while (loan.nextStep < CALLBACK_ORDER.size()) {
            String next = CALLBACK_ORDER.get(loan.nextStep);
            JsonNode nextCallback = loan.savedCallbacks.remove(next);
            if (nextCallback == null) {
                log.info("[enquiry {}] waiting for: {}, saved for later: {}", id, next, loan.savedCallbacks.keySet());
                return;
            }
            try {
                log.info("[enquiry {}] phase started: {}", id, next);
                runPhase(loan, next, nextCallback);
                log.info("[enquiry {}] phase finished: {}", id, next);
            } catch (Exception e) {
                log.error("[enquiry {}] phase failed: {}, send this callback again to retry", id, next, e);
                return;
            }
            loan.nextStep++;
        }
        log.info("[enquiry {}] all callbacks handled", id);
    }

    private void runPhase(Loan loan, String status, JsonNode callback){
        switch (status) {
            case "converted" -> phase2(loan, callback);
            case "ready for analysis" -> phase3(loan, callback);
            case "ready for proposal" -> phase4(loan, callback);
            case "proposal created" -> phase5(loan, callback);
            case "sent to client" -> phase6(loan, callback);
            case "document generation" -> phase7(loan, callback);
            case "document verification" -> phase8(loan, callback);
            case "ready for disbursement" -> phase9(loan, callback);
            default -> throw new IllegalStateException("no phase for status: " + status);
        }
    }

    private void phase2(Loan loan, JsonNode callback){


        //company & contact details

        loan.appId = callback.get("objectId").asString();
        loan.contactId = callback.get("additionalData").get("contactId").asString();

        ObjectNode company = loan.section("company");
        company.put("mobileNumber", loan.mobileNumber);
        company.put("pan_no", loan.panNo);

        // Company

        JsonNode companyRes = client.put()
                .uri("/api/application/{appId}/company", loan.appId)
                .body(Map.of("company", company))
                .retrieve()
                .body(JsonNode.class);

        loan.companyId = companyRes.get("dataStore").get("company").get("_id").asString();
        log.info("[enquiry {}] company created, appId={}, contactId={}, companyId={}", loan.enquiryId, loan.appId, loan.contactId, loan.companyId);

        // Company Address

        JsonNode companyAddressRes = client.put()
                .uri("/api/company/{companyId}/address", loan.companyId)
                .body(Map.of("address", loan.section("companyAddress")))
                .retrieve()
                .body(JsonNode.class);

        JsonNode companyBankRes = client.put()
                .uri("/api/company/{companyId}/bankDetails", loan.companyId)
                .body(Map.of("bankDetails", loan.section("companyBankDetails")))
                .retrieve()
                .body(JsonNode.class);

        log.info("[enquiry {}] company details added", loan.enquiryId);


        JsonNode contactAadhaarRes = client.post()
                .uri("/api/contact/{contactId}", loan.contactId)
                .body(Map.of("aadhaar_no", loan.aadhaarNo))
                .retrieve()
                .body(JsonNode.class);


        // Contact Address

        JsonNode contactAddressRes = client.put()
                .uri("/api/contact/{contactId}/address", loan.contactId)
                .body(Map.of("address", loan.section("contactAddress")))
                .retrieve()
                .body(JsonNode.class);

        JsonNode contactBankRes = client.put()
                .uri("/api/contact/{contactId}/bankDetails", loan.contactId)
                .body(Map.of("bankDetails", loan.section("contactBankDetails")))
                .retrieve()
                .body(JsonNode.class);

        log.info("[enquiry {}] contact details added", loan.enquiryId);

        Map<String, Object> relatedParty = new HashMap<>();
        relatedParty.put("_id", Long.valueOf(loan.contactId));
        relatedParty.put("fieldName", "contact");
        relatedParty.put("objectType", "contact");

        Map<String, Object> relations = new HashMap<>();
        relations.put("_id", 4);
        relations.put("name", "Proprietor");
        relations.put("type", "company");

        Map<String, Object> relatedParties = new HashMap<>();
        relatedParties.put("relatedParty", relatedParty);
        relatedParties.put("relations", relations);

        Map<String, Object> relatedPartiesBody = new HashMap<>();
        relatedPartiesBody.put("relatedParties", relatedParties);

        JsonNode companyRelPartiesRes = client.put()
                .uri("/api/company/{companyId}/relatedParties", loan.companyId)
                .body(relatedPartiesBody)
                .retrieve()
                .body(JsonNode.class);

        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 1");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
                .retrieve()
                .body(JsonNode.class);

        // waiting for "ready for analysis"
    }

    private void phase3(Loan loan, JsonNode callback){

        // applicants

        Map<String, Object> applicant = new HashMap<>();

        applicant.put("_id", loan.companyId); // companyId for company
        applicant.put("objectType", "company"); // "company" for company
        applicant.put("fieldName", "company");

        Map<String, Object> applicants = new HashMap<>();

        applicants.put("flag", false);
        applicants.put("roleOnApplication", "Applicant");
        applicants.put("applicant", applicant);

        Map<String, Object> applicantsBody = new HashMap<>();
        applicantsBody.put("applicants", applicants);


        client.put()
                .uri("/api/application/{appId}/applicants?loanProductId={loanProductId}", loan.appId, loan.loanProductId)
                .body(applicantsBody)
                .retrieve()
                .body(JsonNode.class);

        log.info("[enquiry {}] applicant added", loan.enquiryId);

        Map<String, Object> coApplicant = new HashMap<>();

        coApplicant.put("_id", loan.contactId);
        coApplicant.put("objectType", "contact");
        coApplicant.put("fieldName", "contact");

        Map<String, Object> coApplicants = new HashMap<>();

        coApplicants.put("flag", false);
        coApplicants.put("roleOnApplication", "Co-Applicant");
        coApplicants.put("applicant", coApplicant);

        Map<String, Object> coApplicantsBody = new HashMap<>();
        coApplicantsBody.put("applicants", coApplicants);

        try {
            client.put()
                    .uri("/api/application/{appId}/applicants", loan.appId)
                    .body(coApplicantsBody)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (Exception e) {
            throw new RuntimeException("adding co-applicant failed", e);
        }

        log.info("[enquiry {}] co-applicant added", loan.enquiryId);

        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 2");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
                .retrieve()
                .body(JsonNode.class);

        // waiting for "ready for proposal"
    }

    private void phase4(Loan loan, JsonNode callback){

        // credit limit & proposal

        JsonNode creditLimitRes = client.put()
                .uri("/api/application/{appId}/creditLimitRequest", loan.appId)
                .body(Map.of("creditLimitRequest", loan.section("creditLimitRequest")))
                .retrieve()
                .body(JsonNode.class);

        log.info("bofore proposal - Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 3");


        JsonNode proposalRes = null;
        try {
            proposalRes = client.put()
                    .uri("/api/application/{appId}/proposal?loanProductId={loalProductId}", loan.appId, loan.loanProductId)
                    .body(Map.of("proposal", loan.section("proposal")))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (Exception e) {
            log.warn("[enquiry {}] creating proposal failed, continuing to next stage", loan.enquiryId, e);
        }

        log.info("proposalRes{}", proposalRes);

        log.info("sleeping for 2 mins");
        try {
            Thread.sleep(120000);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }

        log.info("after proposal & 3min - Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 3,4");

//        var selfClient = client.mutate().baseUrl("http://localhost:8080").build();
        String curStage = getStage(loan.appId, loan.loanProductId);
        if(curStage.equals("4")){
//            selfClient.post()
//                    .uri("/callbackCheck")
//                    .body(Map.of("status", "Proposal Created", "parentObjectId", loan.appId))
//                    .retrieve()
//                    .toBodilessEntity();
            log.info("calling phase5");
            loan.savedCallbacks.putIfAbsent("proposal created", callback);
            phase5(loan, callback);
        }else{
            log.info("curstage:{}",curStage);
        }


//        JsonNode ns = client.get()
//                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
//                .retrieve()
//                .body(JsonNode.class);

        // waiting for "proposal created"

    }

    private void phase5(Loan loan, JsonNode callback){

        // proposal creation bg process

        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 4");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
                .retrieve()
                .body(JsonNode.class);

        //  waiting for "sent to client"
    }

    private void phase6(Loan loan, JsonNode callback){

        //  selfie upload"
        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 5");

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();

        body.add("document", new ClassPathResource("selfie_logo.jpg"));
        body.add("dataset", "{\"tag\":7}");

        var uploadRes = client.put()
                .uri("/api/document/upload?objectType=contact&objectId={contactId}&loanProductId={loanProductId}", loan.contactId, loan.loanProductId)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(body)
                .retrieve()
                .body(String.class);

        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 5");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
                .retrieve()
                .body(JsonNode.class);

        log.info("sleeping for 2 mins");
        try {
            Thread.sleep(120000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        log.info("after next call - Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 6");

        // waiting for "document generation"
    }

    private void phase7(Loan loan, JsonNode callback){

        // log.info("phase7-begin: ");
        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 6");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
                .retrieve()
                .body(JsonNode.class);

        // waiting for "document verification"
    }

    private void phase8(Loan loan, JsonNode callback){

        // log.info("phase8-begin: ");

        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 7");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
                .retrieve()
                .body(JsonNode.class);

        // waiting for "ready for disbursement"
    }

    private void phase9(Loan loan, JsonNode callback){

        // log.info("phase9-begin: ");
        log.info("Current stage: {}",getStage(loan.appId, loan.loanProductId));
        log.info("Supposed stage: 8");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", loan.appId, loan.loanProductId)
                .retrieve()
                .body(JsonNode.class);

        // waiting for "converted to loan"
    }

    private String getStage(String appId, String loanProductId){
        JsonNode node = client.get()
                .uri("/api/application/{appId}/level?levelId=1&loanProductId={loanProductId}", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

        return node.get("stage").get("_id").asString();
    }
}