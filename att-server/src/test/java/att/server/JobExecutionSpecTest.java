package att.server;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobExecutionSpecTest {
    private com.fasterxml.jackson.databind.node.ObjectNode run() {
        var value=ServerRuntime.JSON.createObjectNode();value.put("schemaVersion",RunDefinition.VERSION);value.put("executionType","run");value.put("packageId","p");
        value.putObject("selection").putArray("caseIds").add("suite.C1");return value;
    }
    @Test void executionFingerprintIgnoresRelocationAndBindsLogicalExecution(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var originalPackage=java.nio.file.Files.createDirectories(temp.resolve("original/package"));
        var relocatedPackage=java.nio.file.Files.createDirectories(temp.resolve("relocated/package"));
        var originalConfig=java.nio.file.Files.createDirectories(temp.resolve("original/runtime/config"));
        var relocatedConfig=java.nio.file.Files.createDirectories(temp.resolve("relocated/runtime/config"));
        java.nio.file.Files.writeString(originalPackage.resolve("input.txt"),"selected source");
        java.nio.file.Files.copy(originalPackage.resolve("input.txt"),relocatedPackage.resolve("input.txt"));
        java.nio.file.Files.writeString(originalConfig.resolve("config.yaml"),"environment: SIT\n");
        java.nio.file.Files.copy(originalConfig.resolve("config.yaml"),relocatedConfig.resolve("config.yaml"));
        String packageDigest=SourceRevisionStore.treeDigest(ChangeSetPublisher.PACKAGE_SOURCE,originalPackage);
        String configDigest=SourceRevisionStore.treeDigest(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,originalConfig.getParent());
        var dependencies=java.util.List.of(java.util.Map.<String,Object>of("canonicalPath","input.txt","sourceFingerprint","a".repeat(64)),
                java.util.Map.<String,Object>of("canonicalPath","templates/FORM/template.yaml","sourceFingerprint","b".repeat(64)));
        String closure=ExecutionFingerprint.selectedDependencies(dependencies);
        String reversed=ExecutionFingerprint.selectedDependencies(java.util.List.of(dependencies.get(1),dependencies.get(0)));
        assertEquals(closure,reversed);
        String narrower=ExecutionFingerprint.selectedDependencies(java.util.List.of(dependencies.get(0)));
        assertNotEquals(closure,narrower);

        var definition=run();
        var spec=new JobExecutionSpec(definition,"a".repeat(64),null);
        var source=new SourceContext("p","registration","package-a","config-a","SIT","schema","product","commit");
        String fingerprint=ExecutionFingerprint.approved("run",spec,source,packageDigest,configDigest,closure);
        var reordered=ServerRuntime.JSON.createObjectNode();
        definition.fields().forEachRemaining(field->reordered.set(field.getKey(),field.getValue()));
        var firstField=definition.fieldNames().next();
        var firstValue=reordered.remove(firstField);
        reordered.set(firstField,firstValue);
        var relocatedSpec=new JobExecutionSpec(reordered,"b".repeat(64),null);
        var relocatedSource=new SourceContext("p","new-registration","package-b","config-b","SIT","schema","product","commit");
        assertEquals(fingerprint,ExecutionFingerprint.approved("run",relocatedSpec,relocatedSource,
                SourceRevisionStore.treeDigest(ChangeSetPublisher.PACKAGE_SOURCE,relocatedPackage),
                SourceRevisionStore.treeDigest(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,relocatedConfig.getParent()),reversed));
        assertNotEquals(fingerprint,ExecutionFingerprint.approved("run",spec,source,packageDigest,configDigest,narrower));
        for(SourceContext changed:java.util.List.of(
                new SourceContext("p","registration","package-a","config-a","UAT","schema","product","commit"),
                new SourceContext("p","registration","package-a","config-a","SIT","new-schema","product","commit"),
                new SourceContext("p","registration","package-a","config-a","SIT","schema","product","new-commit")))
            assertNotEquals(fingerprint,ExecutionFingerprint.approved("run",spec,changed,packageDigest,configDigest,closure));

        java.nio.file.Files.writeString(relocatedPackage.resolve("input.txt"),"changed source");
        assertNotEquals(fingerprint,ExecutionFingerprint.approved("run",spec,source,
                SourceRevisionStore.treeDigest(ChangeSetPublisher.PACKAGE_SOURCE,relocatedPackage),configDigest,closure));
        java.nio.file.Files.writeString(relocatedConfig.resolve("config.yaml"),"environment: UAT\n");
        assertNotEquals(fingerprint,ExecutionFingerprint.approved("run",spec,source,packageDigest,
                SourceRevisionStore.treeDigest(ChangeSetPublisher.CENTRAL_RUNTIME_CONFIG,relocatedConfig.getParent()),closure));

        definition.putObject("selection").putArray("caseIds").add("suite.C2");
        assertNotEquals(fingerprint,ExecutionFingerprint.approved("run",
                new JobExecutionSpec(definition,"a".repeat(64),null),source,packageDigest,configDigest,closure));

        var target=ServerRuntime.JSON.createObjectNode();
        target.put("schemaVersion",RunDefinition.VERSION).put("executionType","run").put("packageId","p");
        target.putObject("target").put("type","template").put("id","FORM");
        var inputs=target.putObject("input").putObject("inputs");
        inputs.put("value","approved");
        var originalInput=new JobExecutionSpec(target,"a".repeat(64),null);
        String inputFingerprint=ExecutionFingerprint.approved("run",originalInput,source,packageDigest,configDigest,closure);
        inputs.put("value","changed");
        assertNotEquals(inputFingerprint,ExecutionFingerprint.approved("run",
                new JobExecutionSpec(target,"a".repeat(64),null),source,packageDigest,configDigest,closure));
        assertFalse(originalInput.json().contains(inputFingerprint),"The private cache identity must stay out of retained specs");
    }

    @Test void schemaAndPackageRelativeSourceAreStrict() throws Exception {
        for(String path:new String[]{"/srv/private/file.yaml","../file.yaml","C:/private/file.yaml","dir/../file.yaml","dir\\file.yaml"})
            assertThrows(IllegalArgumentException.class,()->new JobExecutionSpec(run(),"a".repeat(64),path));
        JobExecutionSpec spec=new JobExecutionSpec(run(),"a".repeat(64),"testcase/cases.xlsx");
        var unknown=spec.view();unknown.put("schemaVersion","future");
        String unsupported=unknown.toString();assertThrows(IllegalArgumentException.class,()->JobExecutionSpec.parse(unsupported));
        unknown=spec.view();unknown.put("packageRoot","/private");String unexpected=unknown.toString();
        assertThrows(IllegalArgumentException.class,()->JobExecutionSpec.parse(unexpected));
    }
    @Test void workerTransportCannotEnterTheBrowserDefinition() {
        var badRun=run();badRun.put("packageRoot","/private");
        assertThrows(IllegalArgumentException.class,()->new JobExecutionSpec(badRun,"a".repeat(64),null));
        var definition=ServerRuntime.JSON.createObjectNode();definition.put("executionType","load");definition.put("packageId","p");definition.putObject("scenario");definition.put("config","/private/config.yaml");
        var load=definition;assertThrows(IllegalArgumentException.class,()->new JobExecutionSpec(load,"a".repeat(64),null));
    }
    @Test void definitionsAreCopiedAndRetentionIsByteBounded() throws Exception {
        var definition=run();JobExecutionSpec spec=new JobExecutionSpec(definition,"a".repeat(64),null);
        definition.put("packageId","changed");spec.definition().put("packageId","changed");
        assertEquals("p",JobExecutionSpec.parse(spec.json()).definition().path("packageId").asText());
        assertThrows(IllegalArgumentException.class,()->JobExecutionSpec.parse(" ".repeat(JobExecutionSpec.MAX_BYTES+1)));
        var large=ServerRuntime.JSON.createObjectNode();large.put("executionType","load");large.put("packageId","p");large.putObject("scenario").put("description","漢".repeat(JobExecutionSpec.MAX_BYTES/2));
        JobExecutionSpec overLimit=new JobExecutionSpec(large,"a".repeat(64),null);
        assertThrows(IllegalArgumentException.class,overLimit::json);
    }

    @Test void retainedSourceProvenanceAllowsValueFreeDependencyClosureAndRejectsUnknownFields() throws Exception {
        var definition=run();JobExecutionSpec spec=new JobExecutionSpec(definition,"a".repeat(64),null);
        var provenance=ServerRuntime.JSON.createObjectNode();provenance.put("schemaVersion","att-job-source-provenance/v1");
        provenance.set("revisions",ServerRuntime.JSON.createObjectNode().put("schemaVersion","att-source-revision-set/v1"));
        provenance.put("validationFingerprint","b".repeat(64));provenance.put("snapshotState","RETAINED");
        var dependency=provenance.putArray("dependencyClosure").addObject();
        dependency.put("schemaVersion","att-source-dependency/v1");dependency.put("kind","FILE");
        dependency.put("packageId","p");dependency.put("environment","SIT");dependency.put("logicalId","value.txt");
        dependency.put("canonicalPath","files/value.txt");dependency.put("sourceFingerprint","c".repeat(64));
        dependency.put("relationship","file-expression");dependency.put("callSite","templates/SIMPLE/template.yaml");
        dependency.put("certainty","KNOWN");
        JobExecutionSpec enriched=spec.withSourceProvenance(ServerRuntime.JSON.convertValue(provenance,java.util.Map.class));
        JobExecutionSpec parsed=JobExecutionSpec.parse(enriched.json());
        assertFalse(spec.view().has("sourceProvenance"));
        assertEquals("files/value.txt",parsed.view().path("sourceProvenance").path("dependencyClosure").get(0).path("canonicalPath").asText());
        assertFalse(parsed.json().contains("file-content"));

        ((com.fasterxml.jackson.databind.node.ObjectNode)provenance.path("dependencyClosure").get(0)).put("secretValue","must-not-be-retained");
        assertThrows(IllegalArgumentException.class,()->spec.withSourceProvenance(ServerRuntime.JSON.convertValue(provenance,java.util.Map.class)));
    }
}
