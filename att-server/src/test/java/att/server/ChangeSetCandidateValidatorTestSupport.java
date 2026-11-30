package att.server;

import att.server.api.WorkerRequest;
import att.validation.SourceCandidateValidator;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** In-process Engine adapter for publisher tests; production always supplies the Worker executor. */
final class ChangeSetCandidateValidatorTestSupport {
    private ChangeSetCandidateValidatorTestSupport() { }

    static ChangeSetCandidateValidator create() {
        return new ChangeSetCandidateValidator((packageRoot,configFile,request)->execute(packageRoot,configFile,request));
    }

    private static ChangeSetCandidateValidator.OperationResponse execute(
            Path packageRoot,Path configFile,WorkerRequest request) throws Exception {
        Path runtime=att.config.RuntimeConfigPath.root(configFile);
        SourceCandidateValidator validator=new SourceCandidateValidator();
        byte[] result;
        byte[] payload=null;
        switch(request.sourceOperation) {
            case "candidate-package":
                result=ServerRuntime.JSON.writeValueAsBytes(validator.validatePackage(packageRoot,configFile,runtime,
                        request.sourceOperationPackageId,request.sourceOperationRevisions,
                        request.sourceOperationValidationFingerprint));
                break;
            case "candidate-central":
                result=ServerRuntime.JSON.writeValueAsBytes(request.sourceOperationBaselineConfigPath==null
                        ?validator.validateCentralConfig(configFile,runtime,request.sourceOperationRevisions,
                                request.sourceOperationValidationFingerprint)
                        :validator.validateCentralConfig(configFile,runtime,
                                Path.of(request.sourceOperationBaselineConfigPath),request.sourceOperationRevisions,
                                request.sourceOperationValidationFingerprint));
                break;
            case "testcase-snapshot":
                payload=validator.generateSnapshot(packageRoot,configFile,runtime,request.sourceOperationWorkbookPath);
                Map<String,Object> metadata=new LinkedHashMap<>();
                metadata.put("schemaVersion","att-source-snapshot/v1");
                metadata.put("workbookPath",request.sourceOperationWorkbookPath);
                metadata.put("snapshotBytes",Long.valueOf(payload.length));
                metadata.put("snapshotSha256",sha256(payload));
                result=ServerRuntime.JSON.writeValueAsBytes(metadata);
                break;
            default:
                throw new IllegalArgumentException("Unsupported test source operation");
        }
        return new ChangeSetCandidateValidator.OperationResponse(result,payload);
    }

    private static String sha256(byte[] value) throws Exception {
        byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest(value);
        StringBuilder text=new StringBuilder(hash.length*2);
        for(byte item:hash)text.append(String.format(java.util.Locale.ROOT,"%02x",item&0xff));
        return text.toString();
    }
}
