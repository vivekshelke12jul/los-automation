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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@RestController
public class MainController {

    private static final Logger log = LoggerFactory.getLogger(MainController.class);

    private static RestClient client = RestClient.builder()
            .baseUrl("BASE_URL")
            // Logs every LOS call. Bodies are left out: they hold the PASSWORD, PAN and Aadhaar.
            .requestInterceptor((request, body, execution) -> {
                long start = System.currentTimeMillis();
                var response = execution.execute(request, body);
                log.info("LOS {} {} -> {} ({} ms)", request.getMethod(), request.getURI().getPath(),
                        response.getStatusCode().value(), System.currentTimeMillis() - start);
                return response;
            })
            .build();

    // Everything /init must be given. Sections are sent to LOS as they are.
    private static final List<String> REQUIRED_VALUES = List.of(
            "loanProductId", "mobileNumber", "panNo", "aadhaarNo");
    private static final List<String> REQUIRED_SECTIONS = List.of(
            "enquiry", "consent", "company", "companyAddress", "companyBankDetails",
            "contactAddress", "contactBankDetails", "creditLimitRequest", "proposal");

    // The /init request of the current loan, used by all phases
    private static JsonNode loanData;

    private String mobileNumber;
    private String panNo;
    private String aadhaarNo;

    private static String loanProductId;
    private static String enquiryId;
    private static String appId;
    private static String contactId;
    private static String companyId;

    // Callbacks are run strictly in this order, whatever order they arrive in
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

    // Single thread, so phases never overlap. The two fields below are only touched on it.
    private final ExecutorService callbackWorker = Executors.newSingleThreadExecutor();
    private final Map<String, JsonNode> savedCallbacks = new HashMap<>();
    private int nextStep = 0;


    public MainController(@Value("${los.username}") String username,
                          @Value("${los.PASSWORD}") String PASSWORD){
        // Login
        JsonNode node = client.post()
                .uri("/login")
                .body(Map.of(
                        "username", username,
                        "PASSWORD", PASSWORD,
                        "productValue", 32
                )).retrieve()
                .body(JsonNode.class);
        String token = node.get("token").asString();
        client = client.mutate()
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

        // New loan, start the callback sequence from the beginning
        callbackWorker.submit(() -> {
            savedCallbacks.clear();
            nextStep = 0;
        });

        MainController.loanProductId = loanProductId;
        loanData = request;
        mobileNumber = request.get("mobileNumber").asString();
        panNo = request.get("panNo").asString();
        aadhaarNo = request.get("aadhaarNo").asString();

        ObjectNode enquiryBody = section("enquiry");
        enquiryBody.put("mobileNumber", mobileNumber);
        enquiryBody.put("pan_no", panNo);
        enquiryBody.put("aadhaar_no", aadhaarNo);

        // Enquiry
        JsonNode enquiryRes = client.put()
                .uri("/api/enquiry")
                .body(enquiryBody)
                .retrieve()
                .body(JsonNode.class);

        enquiryId = enquiryRes.get("dataStore").get("_id").asString();
        log.info("enquiry created, enquiryId={}", enquiryId);

        // Consent

        ObjectNode consent = section("consent");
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

        log.info("3 consents added");

        client.post()
                .uri("/api/custom/enquiry/{enquiry_id}/convert", enquiryId)
                .retrieve()
                .toBodilessEntity();

        log.info("init-end: enquiry & concents, waiting for \"converted\"");

        return ResponseEntity.ok("success");
    }

    // A copy of one section of the /init request
    private static ObjectNode section(String name){
        return (ObjectNode) loanData.get(name).deepCopy();
    }


    @PostMapping("/callbackCheck")
    public String callbackCheck(@RequestBody JsonNode callback){
        callbackWorker.submit(() -> handle(callback));
        return "accepted";
    }

    // Saves the callback, then runs every phase whose turn has come
    private void handle(JsonNode callback){
        String status = callback.path("status").asString("").trim().toLowerCase();
        log.info("callback received: {}, parentObjectId={}", status, callback.path("parentObjectId").asString(""));

        int step = CALLBACK_ORDER.indexOf(status);
        if (step == -1) {
            log.warn("no phase mapped for status '{}', ignoring callback: {}", status, callback);
            return;
        }
        if (step < nextStep) {
            // Sent again: rerun only this phase, the sequence stays where it is
            try {
                log.info("phase re-triggered: {}", status);
                runPhase(status, callback);
                log.info("re-triggered phase finished: {}", status);
            } catch (Exception e) {
                log.error("re-triggered phase failed: {}, send this callback again to retry", status, e);
            }
            return;
        }
        savedCallbacks.put(status, callback);

        while (nextStep < CALLBACK_ORDER.size()) {
            String next = CALLBACK_ORDER.get(nextStep);
            JsonNode nextCallback = savedCallbacks.remove(next);
            if (nextCallback == null) {
                log.info("waiting for: {}, saved for later: {}", next, savedCallbacks.keySet());
                return;
            }
            try {
                log.info("phase started: {}", next);
                runPhase(next, nextCallback);
                log.info("phase finished: {}", next);
            } catch (Exception e) {
                log.error("phase failed: {}, send this callback again to retry", next, e);
                return;
            }
            nextStep++;
        }
        log.info("all callbacks handled");
    }

    private void runPhase(String status, JsonNode callback){
        switch (status) {
            case "converted" -> phase2(callback);
            case "ready for analysis" -> phase3(callback);
            case "ready for proposal" -> phase4(callback);
            case "proposal created" -> phase5(callback);
            case "sent to client" -> phase6(callback);
            case "document generation" -> phase7(callback);
            case "document verification" -> phase8(callback);
            case "ready for disbursement" -> phase9(callback);
            default -> throw new IllegalStateException("no phase for status: " + status);
        }
    }

    public String phase2(@RequestBody JsonNode callback){

//        log.info("phase2-begin: company & contact details");

        appId = callback.get("objectId").asString();
        contactId = callback.get("additionalData").get("contactId").asString();

        ObjectNode company = section("company");
        company.put("mobileNumber", mobileNumber);
        company.put("pan_no", panNo);

        // Company

        JsonNode companyRes = client.put()
                .uri("/api/application/{appId}/company", appId)
                .body(Map.of("company", company))
                .retrieve()
                .body(JsonNode.class);

        companyId = companyRes.get("dataStore").get("company").get("_id").asString();
        log.info("company created, appId={}, contactId={}, companyId={}", appId, contactId, companyId);

        // Company Address

        JsonNode companyAddressRes = client.put()
                .uri("/api/company/{companyId}/address", companyId)
                .body(Map.of("address", section("companyAddress")))
                .retrieve()
                .body(JsonNode.class);

        JsonNode companyBankRes = client.put()
                .uri("/api/company/{companyId}/bankDetails", companyId)
                .body(Map.of("bankDetails", section("companyBankDetails")))
                .retrieve()
                .body(JsonNode.class);

        log.info("company details added");


        JsonNode contactAadhaarRes = client.post()
                .uri("/api/contact/{contactId}", contactId)
                .body(Map.of("aadhaar_no", aadhaarNo))
                .retrieve()
                .body(JsonNode.class);


        // Contact Address

        JsonNode contactAddressRes = client.put()
                .uri("/api/contact/{contactId}/address", contactId)
                .body(Map.of("address", section("contactAddress")))
                .retrieve()
                .body(JsonNode.class);

        JsonNode contactBankRes = client.put()
                .uri("/api/contact/{contactId}/bankDetails", contactId)
                .body(Map.of("bankDetails", section("contactBankDetails")))
                .retrieve()
                .body(JsonNode.class);

        log.info("contact details added");

        Map<String, Object> relatedParty = new HashMap<>();
        relatedParty.put("_id", Long.valueOf(contactId));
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
                .uri("/api/company/{companyId}/relatedParties", companyId)
                .body(relatedPartiesBody)
                .retrieve()
                .body(JsonNode.class);

        // Next stage

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("next stage response: {}", ns);
//        log.info("phase2-end: waiting for \"ready for analysis\"");

        return "success";
    }

    public String phase3(@RequestBody JsonNode callback){
//        log.info("phase3-begin: applicants");
        Map<String, Object> applicant = new HashMap<>();

        applicant.put("_id", companyId); // companyId for company
        applicant.put("objectType", "company"); // "company" for company
        applicant.put("fieldName", "company");

        Map<String, Object> applicants = new HashMap<>();

        applicants.put("flag", false);
        applicants.put("roleOnApplication", "Applicant");
        applicants.put("applicant", applicant);

        Map<String, Object> applicantsBody = new HashMap<>();
        applicantsBody.put("applicants", applicants);


        client.put()
                .uri("/api/application/{appId}/applicants?loanProductId={loanProductId}", appId, loanProductId)
                .body(applicantsBody)
                .retrieve()
                .body(JsonNode.class);

        log.info("applicant added");

        Map<String, Object> coApplicant = new HashMap<>();

        coApplicant.put("_id", contactId);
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
                    .uri("/api/application/{appId}/applicants", appId)
                    .body(coApplicantsBody)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (Exception e) {
            throw new RuntimeException("adding co-applicant failed", e);
        }

        log.info("co-applicant added");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("next stage response: {}", ns);
//        log.info("phase3-end: applicants, waiting for \"ready for proposal\"");

        return "success";
    }

    public String phase4(@RequestBody JsonNode callback){

//        log.info("phase4-begin: credit limit & proposal");

        JsonNode creditLimitRes = client.put()
                .uri("/api/application/{appId}/creditLimitRequest", appId)
                .body(Map.of("creditLimitRequest", section("creditLimitRequest")))
                .retrieve()
                .body(JsonNode.class);

        log.info("credit limit response: {}", creditLimitRes);

        JsonNode proposalRes = null;
        try {
            proposalRes = client.put()
                    .uri("/api/application/{appId}/proposal?loanProductId={loalProductId}", appId, loanProductId)
                    .body(Map.of("proposal", section("proposal")))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (Exception e) {
            log.warn("creating proposal failed, continuing to next stage", e);
        }

        log.info("proposal response: {}", proposalRes);

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("next stage response: {}", ns);
//        log.info("phase4-end: credit limit & proposal, waiting for \"proposal created\"");

        return "success";

    }

    public String phase5(@RequestBody JsonNode callback){

//        log.info("phase5-begin: proposal creation bg process");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("next stage response: {}", ns);
//        log.info("phase5-end: proposal creation bg process, waiting for \"sent to client\"");

        return "success";
    }

    public String phase6(@RequestBody JsonNode callback){

//        log.info("phase6-begin: selfie upload");

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();

        body.add("document", new ClassPathResource("selfie_logo.jpg"));
        body.add("dataset", "{\"tag\":7}");

        var uploadRes = client.put()
                .uri("/api/document/upload?objectType=contact&objectId={contactId}&loanProductId={loanProductId}", contactId, loanProductId)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(body)
                .retrieve()
                .body(String.class);


        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("selfie upload response: {}", uploadRes);
//        log.info("phase6-end: selfie uploaded, waiting for \"document generation\"");
        return "success";
    }

    public String phase7(@RequestBody JsonNode callback){

//        log.info("phase7-begin: ");


        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("next stage response: {}", ns);
//        log.info("phase7-end: , waiting for \"document verification\"");

        return "success";
    }

    public String phase8(@RequestBody JsonNode callback){

//        log.info("phase8-begin: ");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("next stage response: {}", ns);
//        log.info("phase8-end: , waiting for \"ready for disbursement\"");

        return "success";
    }

    public String phase9(@RequestBody JsonNode callback){

//        log.info("phase9-begin: ");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

//        log.info("next stage response: {}", ns);
//        log.info("phase9-end: , waiting for\"converted to loan\"");

        return "success";
    }

}
