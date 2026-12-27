package in.finezza.los_automation.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@RestController
public class MainController {

    private static RestClient client = RestClient.builder()
            .baseUrl("BASE_URL")
            .build();

    private String mobileNumber = "9876543246";
    private String panNo = "BKLPM7394I";
    private String aadhaarNo = "234523452345";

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

    }

    @PostMapping("/init")
    public String init(@RequestParam String loanProductId, @RequestParam String mobileNumber, @RequestParam String panNo){

        // New loan, start the callback sequence from the beginning
        callbackWorker.submit(() -> {
            savedCallbacks.clear();
            nextStep = 0;
        });

        MainController.loanProductId = loanProductId;
        this.mobileNumber = mobileNumber;
        this.panNo = panNo;

        Map<String, Object> enquiryBody = new LinkedHashMap<>();
        enquiryBody.put("title", "Mr.");
        enquiryBody.put("firstName", "Sanju");
        enquiryBody.put("lastName", "Samson");
        enquiryBody.put("gender", "Male");
        enquiryBody.put("mobileNumber", mobileNumber);
        enquiryBody.put("dob", "18/10/1991");
        enquiryBody.put("line1", "403,Smart");
        enquiryBody.put("pincode", "394210");
        enquiryBody.put("companyName", "Gromor");
        enquiryBody.put("pan_no", panNo);
        enquiryBody.put("source", "Meesho");
        enquiryBody.put("loanPurpose", "Working Capital");
        enquiryBody.put("email", "ss@gmail.com");
        enquiryBody.put("loanProduct", "Superb Solutions");
        enquiryBody.put("requestedAmount", "100000");
        enquiryBody.put("tenure", "12");
        enquiryBody.put("aadhaar_no", aadhaarNo);

        
        // Enquiry
        JsonNode enquiryRes = client.put()
                .uri("/api/enquiry")
                .body(enquiryBody)
                .retrieve()
                .body(JsonNode.class);

//        IO.println(enquiryRes);
        enquiryId = enquiryRes.get("dataStore").get("_id").asString();

        // Consent

        Map<String, Object> consentDetails = new HashMap<>();
        consentDetails.put("timeStamp", "16/03/2025 19:09:29");
        consentDetails.put("ip", "127.0.0.1");
        consentDetails.put("appProvider", "AVX Customer App");
        consentDetails.put("userAgent", "PostmanRuntime/7.37.3");

        Map<String, Object> consent = new HashMap<>();
        consent.put("consentAuth", "Bureau Consent");
        consent.put("mobile", mobileNumber);
        consent.put("consentDetails", consentDetails);
        consent.put("objectType", null);
        consent.put("objectId", null);
        consent.put("consentFor", null);
        consent.put("consentMode", "Portal");
        consent.put("name", "Def egd");
        consent.put("consentType", "External Link");

        Map<String, Object> consent1 = new HashMap<>();
        consent1.put("consent", consent);

        var c1Res = client.put()
                .uri("/api/enquiry/{enquiry_id}/consent", enquiryId)
                .body(consent1)
                .retrieve()
                .body(JsonNode.class);

        Map<String, Object> kycConsent = new HashMap<>(consent);
        kycConsent.put("consentAuth", "KYC Consent");

        Map<String, Object> consent2 = new HashMap<>();
        consent2.put("consent", kycConsent);

        var c2Res = client.put()
                .uri("/api/enquiry/{enquiry_id}/consent", enquiryId)
                .body(consent2)
                .retrieve()
                .body(String.class);

        Map<String, Object> dataSharingConsent = new HashMap<>(consent);
        dataSharingConsent.put("consentAuth", "Data Sharing");

        Map<String, Object> consent3 = new HashMap<>();
        consent3.put("consent", dataSharingConsent);

        var c3Res = client.put()
                .uri("/api/enquiry/{enquiry_id}/consent", enquiryId)
                .body(consent3)
                .retrieve()
                .body(String.class);

        IO.println("3 concents added");

        client.post()
                .uri("/api/custom/enquiry/{enquiry_id}/convert", enquiryId)
                .retrieve()
                .toBodilessEntity();

        IO.println("lead created");

        return "success";
    }


    @PostMapping("/callbackCheck")
    public String callbackCheck(@RequestBody JsonNode callback){
        callbackWorker.submit(() -> handle(callback));
        return "accepted";
    }

    // Saves the callback, then runs every phase whose turn has come
    private void handle(JsonNode callback){
        String status = callback.path("status").asString("").trim().toLowerCase();
        IO.println("callback received, status: " + status);

        int step = CALLBACK_ORDER.indexOf(status);
        if (step == -1) {
            IO.println("no phase mapped for status, ignoring callback: " + callback);
            return;
        }
        if (step < nextStep) {
            IO.println("already handled, ignoring callback: " + status);
            return;
        }
        savedCallbacks.put(status, callback);

        while (nextStep < CALLBACK_ORDER.size()) {
            String next = CALLBACK_ORDER.get(nextStep);
            JsonNode nextCallback = savedCallbacks.remove(next);
            if (nextCallback == null) {
                IO.println("waiting for: " + next + ", saved for later: " + savedCallbacks.keySet());
                return;
            }
            try {
                runPhase(next, nextCallback);
            } catch (Exception e) {
                IO.println("phase failed for: " + next + ", send this callback again to retry");
                e.printStackTrace();
                return;
            }
            nextStep++;
        }
        IO.println("all callbacks handled");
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

        appId = callback.get("objectId").asString();
        contactId = callback.get("additionalData").get("contactId").asString();

        Map<String, Object> company = new HashMap<>();
        company.put("mobileNumber", mobileNumber);
        company.put("companyName", "Test Company Name");
        company.put("pan_no", panNo);
        company.put("firmType", 1);
        company.put("tradeName", "Trade Name Tests");
        company.put("noOfEmployees", 50);
        company.put("email", "test@test.com");
        company.put("gstn", "27ABCDE1234F1Z5");
        company.put("doi", "12/12/2008");
        company.put("industry", "Automobiles");
        company.put("subIndustry", "Vehicles");
        company.put("sector", Map.of("_id",2));

        Map<String, Object> companyBody = new HashMap<>();
        companyBody.put("company", company);

        // Company

        JsonNode companyRes = client.put()
                .uri("/api/application/{appId}/company", appId)
                .body(companyBody)
                .retrieve()
                .body(JsonNode.class);

        companyId = companyRes.get("dataStore").get("company").get("_id").asString();

        Map<String, Object> companyAddress = new HashMap<>();

        companyAddress.put("pincode", 600002);
        companyAddress.put("addressTypes", "Permanent Address");
        companyAddress.put("line1", "Andheri East");
        companyAddress.put("line2", "J.B. Nagar");
        companyAddress.put("locality", "Chakala");
        companyAddress.put("landMark", "Marol Metro Station");
        companyAddress.put("residingSince", "");
        companyAddress.put("city", "");
        companyAddress.put("state", "");
        companyAddress.put("latitude", "");
        companyAddress.put("longitude", "");
        companyAddress.put("ownershipStatus", "");

        Map<String, Object> companyAddressBody = new HashMap<>();
        companyAddressBody.put("address", companyAddress);

        // Company Address

        JsonNode companyAddressRes = client.put()
                .uri("/api/company/{companyId}/address", companyId)
                .body(companyAddressBody)
                .retrieve()
                .body(JsonNode.class);

        Map<String, Object> companyBankDetails = new HashMap<>();

        companyBankDetails.put("accountType", "Saving Account");
        companyBankDetails.put("acc_no", "131231312");
        companyBankDetails.put("isServiceable", true);
        companyBankDetails.put("isDesignated", true);
        companyBankDetails.put("bank_logo", "Axis Bank");
        companyBankDetails.put("ifsc", "SBIN0002831");
        companyBankDetails.put("accountHolderName", "Sanju");
        companyBankDetails.put("status", "");

        Map<String, Object> companyBankDetailsBody = new HashMap<>();
        companyBankDetailsBody.put("bankDetails", companyBankDetails);

        JsonNode companyBankRes = client.put()
                .uri("/api/company/{companyId}/bankDetails", companyId)
                .body(companyBankDetailsBody)
                .retrieve()
                .body(JsonNode.class);

        IO.println("company details added");


        JsonNode contactAadhaarRes = client.post()
                .uri("/api/contact/{contactId}", contactId)
                .body(Map.of("aadhaar_no", aadhaarNo))
                .retrieve()
                .body(JsonNode.class);


        Map<String, Object> contactAddress = new HashMap<>();

        contactAddress.put("pincode", 600002);
        contactAddress.put("addressTypes", "Permanent Address");
        contactAddress.put("line1", "Andheri East");
        contactAddress.put("line2", "J.B. Nagar");
        contactAddress.put("locality", "Chakala");
        contactAddress.put("landMark", "Marol Metro Station");
        contactAddress.put("residingSince", "");
        contactAddress.put("city", "");
        contactAddress.put("state", "");
        contactAddress.put("latitude", "");
        contactAddress.put("longitude", "");
        contactAddress.put("ownershipStatus", "");

        Map<String, Object> contactAddressBody = new HashMap<>();
        contactAddressBody.put("address", contactAddress);
        
        // Contact Address

        JsonNode contactAddressRes = client.put()
                .uri("/api/contact/{contactId}/address", contactId)
                .body(contactAddressBody)
                .retrieve()
                .body(JsonNode.class);

        Map<String, Object> contactBankDetails = new HashMap<>();

        contactBankDetails.put("accountType", "Saving Account");
        contactBankDetails.put("acc_no", "131231312");
        contactBankDetails.put("bank_logo", "Axis Bank");
        contactBankDetails.put("ifsc", "SBIN0002831");
        contactBankDetails.put("accountHolderName", "Sachin");
        contactBankDetails.put("status", "");
        contactBankDetails.put("isServiceable", true);
        contactBankDetails.put("isDesignated", true);

        Map<String, Object> contactBankDetailsBody = new HashMap<>();
        contactBankDetailsBody.put("bankDetails", contactBankDetails);

        JsonNode contactBankRes = client.put()
                .uri("/api/contact/{contactId}/bankDetails", contactId)
                .body(contactBankDetailsBody)
                .retrieve()
                .body(JsonNode.class);

        IO.println("contact details added");

        Map<String, Object> relatedParty = new HashMap<>();
        relatedParty.put("_id", 37993);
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

        IO.println(ns);
        IO.println("ready for analysis");

        return "success";
    }

    public String phase3(@RequestBody JsonNode callback){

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

        IO.println("applicant added");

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
            e.printStackTrace();
            throw new RuntimeException();
        }

        IO.println("co-applicant added");

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

        IO.println(ns);
        IO.println("ready for proposal");

        return "success";
    }

    public String phase4(@RequestBody JsonNode callback){



        Map<String, Object> tenure = new HashMap<>();

        tenure.put("_id", 11);
        tenure.put("code", "9");
        tenure.put("defaultValue", false);
        tenure.put("loanProductValue", List.of(4, 3, 2, 1));
        tenure.put("version", 1);
        tenure.put("default_inLoanProduct", List.of(4, 3, 2, 1));
        tenure.put("createdDate", "11/09/2024 14:01:15");
        tenure.put("deleted", false);
        tenure.put("createdBy", 28948);
        tenure.put("name", "9");
        tenure.put("modifiedDate", "11/09/2024 14:01:15");
        tenure.put("modifiedBy", 28948);
        tenure.put("locked", false);
        tenure.put("value", 524288);
        tenure.put("in_loanProduct", List.of(
                1, 2, 3, 4, 5, 6, 7, 77, 81, 78,
                83, 88, 89, 90, 100, 103, 104, 105, 106, 107,
                108, 109, 132, 133, 134, 135, 136, 137, 138, 139
        ));

        Map<String, Object> creditLimitRequest = new HashMap<>();

        creditLimitRequest.put("companyName", "Vijay Enterprises");
        creditLimitRequest.put("companyId", 5027785);
        creditLimitRequest.put("roi", 24.5);
        creditLimitRequest.put("creditLimit", 200000);
        creditLimitRequest.put("tenure", tenure);
        creditLimitRequest.put("firstShipmentDate", "21/07/2024");
        creditLimitRequest.put("onboardingDate", "09/10/2012");
        creditLimitRequest.put("fetchDate", "04/07/2025 06:51:36");
        creditLimitRequest.put("fraudAlertFlag", true);
        creditLimitRequest.put("sellerScore", 0);
        creditLimitRequest.put("rtoAcceptReject", null);
        creditLimitRequest.put("version", 2);

// COD Remitted
        creditLimitRequest.put("codRemittedT1", 16086);
        creditLimitRequest.put("codRemittedT2", 31380);
        creditLimitRequest.put("codRemittedT3", 21714);
        creditLimitRequest.put("codRemittedT4", 40560);
        creditLimitRequest.put("codRemittedT5", 37384);
        creditLimitRequest.put("codRemittedT6", 40517);

// AOV
        creditLimitRequest.put("aovT1", 1657.95);
        creditLimitRequest.put("aovT2", 1174.52);
        creditLimitRequest.put("aovT3", 1240.2);
        creditLimitRequest.put("aovT4", 1293.87);
        creditLimitRequest.put("aovT5", 1327.19);
        creditLimitRequest.put("aovT6", 1310.33);

// GMV
        creditLimitRequest.put("gmvT1", 36475);
        creditLimitRequest.put("gmvT2", 49330);
        creditLimitRequest.put("gmvT3", 69451);
        creditLimitRequest.put("gmvT4", 87983);
        creditLimitRequest.put("gmvT5", 88922);
        creditLimitRequest.put("gmvT6", 103516);

// COD GMV
        creditLimitRequest.put("codGmvT1", 17293);
        creditLimitRequest.put("codGmvT2", 27805);
        creditLimitRequest.put("codGmvT3", 33656);
        creditLimitRequest.put("codGmvT4", 33612);
        creditLimitRequest.put("codGmvT5", 39548);
        creditLimitRequest.put("codGmvT6", 64156);

        Map<String, Object> creditLimitRequestBody = new HashMap<>();
        creditLimitRequestBody.put("creditLimitRequest", creditLimitRequest);

        JsonNode creditLimitRes = client.put()
                .uri("/api/application/{appId}/creditLimitRequest", appId)
                .body(creditLimitRequestBody)
                .retrieve()
                .body(JsonNode.class);

        IO.println(creditLimitRes);

        Map<String, Object> proposal = new HashMap<>();

        proposal.put("rate_of_interest", "5.0");
        proposal.put("loan_amount", "1000000");
        proposal.put("no_of_repayments", "12");
//        proposal.put("lineValidity", "12");

        Map<String, Object> proposalBody = new HashMap<>();
        proposalBody.put("proposal", proposal);

        JsonNode proposalRes = null;
        try {
            proposalRes = client.put()
                    .uri("/api/application/{appId}/proposal?loanProductId={loalProductId}", appId, loanProductId)
                    .body(proposalBody)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (Exception e) {
            e.printStackTrace();
        }

        IO.println(proposalRes);

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

        IO.println(ns);
        IO.println("proposal created");

        return "success";

    }

    public String phase5(@RequestBody JsonNode callback){

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

        IO.println(ns);
        IO.println("sent to client");

        return "success";
    }

    public String phase6(@RequestBody JsonNode callback){

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();

        body.add("document", new ClassPathResource("selfie_logo.jpg"));
        body.add("dataset", "{\"tag\":7}");

        var uploadRes = client.put()
                .uri("/api/document/upload?objectType=contact&objectId={contactId}&loanProductId={loanProductId}", contactId, loanProductId)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(body)
                .retrieve()
                .body(String.class);

        IO.println(uploadRes);
        IO.println("Document Generation");
        return "success";
    }

    public String phase7(@RequestBody JsonNode callback){

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

        IO.println(ns);
        IO.println("Document Verification");

        return "success";
    }

    public String phase8(@RequestBody JsonNode callback){

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

        IO.println(ns);
        IO.println("Ready for disbursement");

        return "success";
    }

    public String phase9(@RequestBody JsonNode callback){

        JsonNode ns = client.get()
                .uri("/api/rule/application/{appId}?loanProductId={loanProductId}&triggerNextStage=true", appId, loanProductId)
                .retrieve()
                .body(JsonNode.class);

        IO.println(ns);
        IO.println("Loan");

        return "success";
    }

}
