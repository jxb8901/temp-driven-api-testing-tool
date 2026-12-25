package att.testcase;

import att.config.YamlSupport;
import att.excel.ExcelDataSourceAdapter;
import att.resource.PackageResourceResolver;
import att.validation.DiagnosticCodes;
import att.validation.DiagnosticException;
import att.validation.JsonSchemaVerifier;

import att.validation.SchemaFiles;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.regex.*;

/** Resolves one explicit definition. Only selected inputs cross the resolution boundary. */
public final class TestCaseDefinitionResolver {
    public static final int MAX_RECORDS = 1000;
    public static final int PREVIEW_LIMIT = 10;
    private static final int MAX_SOURCE_BYTES = 1024 * 1024;
    private static final Pattern CASE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final Pattern RESERVED_DEVICE_NAME = Pattern.compile("^(?:[Cc][Oo][Nn]|[Pp][Rr][Nn]|[Aa][Uu][Xx]|[Nn][Uu][Ll]|[Cc][Oo][Mm][1-9]|[Ll][Pp][Tt][1-9])$");
    private static final Pattern CASE_ID_EXPRESSION = Pattern.compile("^\\$\\{DATA\\.([A-Za-z_][A-Za-z0-9_-]*)\\}$");
    private static final Pattern DATA_REFERENCE = Pattern.compile("^DATA\\.([A-Za-z_][A-Za-z0-9_-]*)$");
    private static final Pattern DEFINITION_ID = Pattern.compile("^[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*$");

    public static final class Selected {
        public final String definitionId, flowId, id;
        public final Map<String,Object> inputs;
        public final CaseSourceProvenance source;
        public final List<String> tags;

        private Selected(TestCaseDefinition definition, String id, Map<String,Object> inputs,
                         CaseSourceProvenance source, List<String> rowTags) {
            this.definitionId = definition.id();
            this.flowId = definition.flowId();
            this.id = id;
            this.inputs = Collections.unmodifiableMap(inputs);
            this.source = source;
            Set<String> merged = new LinkedHashSet<>(definition.tags());
            merged.addAll(rowTags);
            this.tags = Collections.unmodifiableList(new ArrayList<>(merged));
        }
    }

    public List<Selected> resolve(Path packageRoot, Path path, Set<String> requested) throws Exception {
        return resolve(packageRoot, Paths.get("testcase"), path, requested);
    }

    public List<Selected> resolve(Path packageRoot, Path casesRoot, Path path, Set<String> requested) throws Exception {
        PackageResourceResolver resources = new PackageResourceResolver(packageRoot);
        Path root = resources.fromInternalPath(packageRoot.resolve(casesRoot), PackageResourceResolver.Kind.DIRECTORY).canonicalPath();
        PackageResourceResolver.PackageResource file = resources
                .resolvePackageRelative(path.toString(), PackageResourceResolver.Kind.FILE);
        String sourceReference = file.logicalName();
        if (!file.canonicalPath().startsWith(root) || !"testcase.yaml".equals(file.canonicalPath().getFileName().toString()))
            throw invalid(sourceReference, "definition", "Select testcase.yaml under resources.testcaseRoot");
        String yaml = decodeUtf8(readBounded(file.canonicalPath(), MAX_SOURCE_BYTES, "Definition"), sourceReference);
        Path schemaFile = SchemaFiles.resolve(packageRoot, "att-testcase-v1.schema.json");
        Object parsed;
        try { parsed = YamlSupport.parse(yaml); }
        catch (RuntimeException failure) {
            throw invalid(sourceReference, "definition", "Test Case Definition YAML could not be parsed");
        }
        Object immutable;
        try { immutable = TestCaseValues.immutableValue(parsed, "definition"); }
        catch (DiagnosticException failure) { throw failure; }
        catch (RuntimeException failure) { throw invalid(sourceReference, "definition", safeMessage(failure, "Definition contains an unsupported YAML value")); }
        if (!(immutable instanceof Map<?,?>)) throw invalid(sourceReference, "definition", "Test Case Definition must be a YAML object");
        Map<String,Object> document = TestCaseValues.object(immutable, "definition");
        try { JsonSchemaVerifier.verify(schemaFile, document); }
        catch (Exception failure) { throw schemaFailure(sourceReference, failure); }

        TestCaseDefinition definition;
        try { definition = parseDefinition(document, sourceReference, MAX_RECORDS); }
        catch (DiagnosticException failure) { throw failure; }
        catch (RuntimeException failure) { throw invalid(sourceReference, "definition", safeMessage(failure, "Test Case Definition could not be normalized")); }

        checkIdentity(root, file, definition.id(), resources);
        List<Selected> selected = new ArrayList<>();
        Set<String> missing = new LinkedHashSet<>(requested);
        Set<String> sourceIds = new HashSet<>(), caseIds = new HashSet<>();
        if (definition.dataSourceType() == null) {
            String id = definition.id() + ".default";
            if (requested.isEmpty() || missing.remove(id))
                selected.add(new Selected(definition, id, definition.directInputs(),
                        CaseSourceProvenance.inline(sourceReference, null, null), Collections.<String>emptyList()));
        } else {
            for (TestCaseDefinition.SourceRecord record : sourceRecords(definition, packageRoot, sourceReference)) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                String sourceId = record.recordId();
                String sourceKey = asciiFold(sourceId);
                if (!sourceIds.add(sourceKey)) throw sourceInvalid(sourceReference, record, "dataSource.caseId",
                        "Source record IDs collide under ASCII case folding", "caseId");
                String caseId = resolveCaseId(definition.caseIdExpression(), sourceId, record.data(), sourceReference, record);
                if (!validCaseId(caseId)) throw sourceInvalid(sourceReference, record, "dataSource.caseId",
                        "Resolved Case ID must be a path-safe segment", caseIdColumn(record, definition.caseIdExpression()),
                        definition.caseIdExpression() != null);
                if (!caseIds.add(asciiFold(caseId))) throw sourceInvalid(sourceReference, record, "dataSource.caseId",
                        "Resolved Case IDs collide under ASCII case folding", caseIdColumn(record, definition.caseIdExpression()),
                        definition.caseIdExpression() != null);
                String qualifiedId = definition.id() + "." + caseId;
                if (qualifiedId.length() > 255) throw invalid(sourceReference, "id", "Qualified Case ID exceeds 255 ASCII characters");
                Map<String,Object> inputs = projectInputs(definition.inputProjection(), record.data(), sourceReference, record);

                if (requested.isEmpty() || missing.remove(qualifiedId))
                    selected.add(new Selected(definition, qualifiedId, inputs, record.sourceProvenance(), record.tags()));
            }
        }
        if (!missing.isEmpty()) throw invalid(sourceReference, "caseIds", "Unknown Case ID: " + missing.iterator().next());
        if (selected.isEmpty()) throw invalid(sourceReference, "caseIds", "Empty Case selection");
        return Collections.unmodifiableList(selected);
    }

    private void checkIdentity(Path root, PackageResourceResolver.PackageResource file, String id,
                               PackageResourceResolver resources) throws Exception {
        int entries = 0;
        long remaining = 32L * MAX_SOURCE_BYTES;
        try (java.util.stream.Stream<Path> tree = Files.walk(root)) {
            Iterator<Path> iterator = tree.iterator();
            while (iterator.hasNext()) {
                Path other = iterator.next();
                if (++entries > 50000) throw invalid(file.logicalName(), "id", "Definition scan limit exceeded");
                if (!"testcase.yaml".equals(other.getFileName().toString()) || other.equals(file.canonicalPath())) continue;
                String name = resources.fromInternalPath(other, PackageResourceResolver.Kind.FILE).logicalName();
                byte[] bytes = readBounded(other, MAX_SOURCE_BYTES, "Definition");
                remaining -= bytes.length;
                if (remaining < 0) throw invalid(name, "id", "Definition byte limit exceeded");
                Object parsed = YamlSupport.parse(decodeUtf8(bytes, name));
                if (parsed instanceof Map && id.equalsIgnoreCase(String.valueOf(((Map<?,?>)parsed).get("id"))))
                    throw invalid(name, "id", "Duplicate Definition ID " + id);
            }
        }
    }

    private TestCaseDefinition parseDefinition(Map<String,Object> document, String sourceReference, int maxRecords) {
        String id = string(document.get("id"), "id");
        if (id.length() > 126 || !DEFINITION_ID.matcher(id).matches() || hasReservedDefinitionSegment(id))
            throw invalid(sourceReference, "id", "Definition ID is not a valid case-preserving dotted ID");
        String flow = string(document.get("flow"), "flow");
        String name = optionalString(document.get("name"));
        String description = optionalString(document.get("description"));
        List<String> tags = stringList(document.get("tags"), "tags");
        String caseIdExpression = optionalString(document.get("caseIdExpression"));
        Map<String,Object> report = document.containsKey("report")
                ? TestCaseValues.immutableObject(document.get("report"), "report") : null;
        if (caseIdExpression != null && !CASE_ID_EXPRESSION.matcher(caseIdExpression).matches())
            throw invalid(sourceReference, "caseIdExpression", "Only a direct ${DATA.key} lookup is supported");

        Object rawDataSource = document.get("dataSource");
        if (rawDataSource == null) {
            Map<String,Object> inputs = TestCaseValues.immutableObject(document.get("inputs"), "inputs");
            return new TestCaseDefinition(id, name, description, flow, null, null, tags, inputs, null,
                    Collections.<TestCaseDefinition.SourceRecord>emptyList(),
                    report, TestCaseValues.extensionFields(document), Collections.<String,Object>emptyMap());
        }
        Map<String,Object> dataSource = TestCaseValues.object(rawDataSource, "dataSource");
        String type = string(dataSource.get("type"), "dataSource.type");
        if (!"inline".equals(type) && !"excel".equals(type)) throw invalid(sourceReference, "dataSource.type",
                "Unsupported Data Source type");
        Map<String,Object> projection = document.containsKey("inputs")
                ? TestCaseValues.immutableObject(document.get("inputs"), "inputs") : null;
        Map<String,Object> dataSourceFields = new LinkedHashMap<String,Object>();
        for (Map.Entry<String,Object> entry : dataSource.entrySet())
            if (!"records".equals(entry.getKey())) dataSourceFields.put(entry.getKey(), entry.getValue());
        if ("excel".equals(type)) {
            // The Definition keeps its authored Excel mapping; resolved workbook rows are ephemeral source records.
            return new TestCaseDefinition(id, name, description, flow, caseIdExpression, type,
                    tags, null, projection, Collections.<TestCaseDefinition.SourceRecord>emptyList(),
                    report, TestCaseValues.extensionFields(document), dataSourceFields);
        }
        Object rawRecords = dataSource.get("records");
        if (!(rawRecords instanceof List<?>)) throw invalid(sourceReference, "dataSource.records", "Inline records must be a list");
        List<?> values = (List<?>) rawRecords;
        if (values.size() > maxRecords) throw invalid(sourceReference, "dataSource.records", "Inline record count exceeds the configured resolution limit");
        List<TestCaseDefinition.SourceRecord> records = new ArrayList<TestCaseDefinition.SourceRecord>();
        for (int index = 0; index < values.size(); index++) {
            Map<String,Object> record = TestCaseValues.object(values.get(index), "dataSource.records[" + index + "]");
            String recordId = string(record.get("recordId"), "dataSource.records[" + index + "].recordId");
            Map<String,Object> data = TestCaseValues.immutableObject(record.get("data"), "dataSource.records[" + index + "].data");
            records.add(new TestCaseDefinition.SourceRecord(recordId,
                    stringList(record.get("tags"), "dataSource.records[" + index + "].tags"), data, index,
                    TestCaseValues.extensionFields(record), CaseSourceProvenance.inline(sourceReference,
                    Integer.valueOf(index), recordId)));
        }
        return new TestCaseDefinition(id, name, description, flow, caseIdExpression, type,
                tags, null, projection, records, report, TestCaseValues.extensionFields(document), dataSourceFields);
    }

    private List<TestCaseDefinition.SourceRecord> sourceRecords(TestCaseDefinition definition, Path packageRoot,
            String sourceReference) throws Exception {
        if (!"excel".equals(definition.dataSourceType())) return definition.records();
        Map<String,Object> source = definition.dataSourceFields();
        String path = string(source.get("path"), "dataSource.path");
        String sheet = string(source.get("sheet"), "dataSource.sheet");
        String caseId = string(source.get("caseId"), "dataSource.caseId");
        String tags = optionalString(source.get("tags"));
        String dataColumns = optionalString(source.get("dataColumns"));
        int headerRows = 1;
        Object configuredHeaderRows = source.get("headerRows");
        if (configuredHeaderRows != null) {
            if (!(configuredHeaderRows instanceof Number))
                throw invalid(sourceReference, "dataSource.headerRows", "Excel headerRows must be an integer");
            double number = ((Number) configuredHeaderRows).doubleValue();
            if (number != Math.rint(number) || number < 1 || number > Integer.MAX_VALUE)
                throw invalid(sourceReference, "dataSource.headerRows", "Excel headerRows must be a positive integer");
            headerRows = (int) number;
        }
        List<ExcelDataSourceAdapter.Record> loaded = ExcelDataSourceAdapter.load(new PackageResourceResolver(packageRoot),
                sourceReference, path, sheet, headerRows, caseId, tags, dataColumns, MAX_RECORDS,
                () -> Thread.currentThread().isInterrupted());
        List<TestCaseDefinition.SourceRecord> records = new ArrayList<TestCaseDefinition.SourceRecord>();
        for (ExcelDataSourceAdapter.Record record : loaded) {
            try {
                records.add(new TestCaseDefinition.SourceRecord(record.recordId(), record.tags(), record.data(),
                        record.index(), Collections.<String,Object>emptyMap(), record.provenance()));
            } catch (RuntimeException failure) {
                throw invalid(record.provenance().sourceReference(), "dataSource.dataColumns",
                        "Excel row contains a value unsupported by att-testcase/v1: " + safeMessage(failure, "invalid value"))
                        .withLocation(record.provenance().sourceReference(), "dataSource.dataColumns",
                                record.provenance().sheet(), record.provenance().row(), null, null, null);
            }
        }
        return records;
    }

    private static boolean hasReservedDefinitionSegment(String id) {
        for (String segment : id.split("\\.")) if (isReservedDeviceName(segment)) return true;
        return false;
    }

    private Map<String,Object> projectInputs(Map<String,Object> projection, Map<String,Object> data,
            String sourceReference, TestCaseDefinition.SourceRecord record) {
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        if (projection == null) {
            result.putAll(data);
            return result;
        }
        for (Map.Entry<String,Object> entry : projection.entrySet()) {
            String inputName = entry.getKey();
            Map<String,Object> binding = TestCaseValues.object(entry.getValue(), "inputs." + inputName);
            if (binding.containsKey("from")) {
                String reference = string(binding.get("from"), "inputs." + inputName + ".from");
                Matcher matcher = DATA_REFERENCE.matcher(reference);
                if (!matcher.matches()) throw invalid(sourceReference, "inputs." + inputName + ".from",
                        "Only a direct DATA.key input binding is supported");
                String key = matcher.group(1);
                if (!data.containsKey(key)) {
                    if ("excel".equals(record.sourceProvenance().sourceType()))
                        throw invalid(sourceReference, "inputs." + inputName + ".from", "A mapped Data Source key is missing");
                    throw invalid(sourceReference, "dataSource.records[" + record.index() + "].data." + key,
                            "A mapped Data Source key is missing");
                }
                result.put(inputName, data.get(key));
            } else if (binding.containsKey("value")) result.put(inputName, binding.get("value"));
            else throw invalid(sourceReference, "inputs." + inputName, "Input binding must contain from or value");
        }
        return result;
    }

    private String resolveCaseId(String expression, String sourceId, Map<String,Object> data,
            String sourceReference, TestCaseDefinition.SourceRecord record) {
        if (expression == null) return sourceId;
        Matcher expressionMatcher = CASE_ID_EXPRESSION.matcher(expression);
        if (!expressionMatcher.matches()) throw invalid(sourceReference, "caseIdExpression", "Only a direct ${DATA.key} lookup is supported");
        String key = expressionMatcher.group(1);
        if (!data.containsKey(key)) {
            if ("excel".equals(record.sourceProvenance().sourceType()))
                throw invalid(sourceReference, "caseIdExpression", "Case ID source key is not mapped by dataColumns");
            throw invalid(sourceReference, "dataSource.records[" + record.index() + "].data." + key,
                    "Case ID source key is missing");
        }
        Object value = data.get(key);
        if (!(value instanceof String)) throw sourceInvalid(sourceReference, record,
                "dataSource.dataColumns." + key, "Case ID source value must be a string", key, true);
        String caseId = (String) value;
        if (!validCaseId(caseId)) throw sourceInvalid(sourceReference, record,
                "dataSource.dataColumns." + key, "Case ID source value is invalid", key, true);
        return caseId;
    }

    private String caseIdColumn(TestCaseDefinition.SourceRecord record, String expression) {
        if (expression == null) return "caseId";
        Matcher matcher = CASE_ID_EXPRESSION.matcher(expression);
        return matcher.matches() ? matcher.group(1) : "caseId";
    }

    private DiagnosticException sourceInvalid(String definitionReference, TestCaseDefinition.SourceRecord record,
            String field, String detail, String columnAlias) {
        return sourceInvalid(definitionReference, record, field, detail, columnAlias, false);
    }

    private DiagnosticException sourceInvalid(String definitionReference, TestCaseDefinition.SourceRecord record,
            String field, String detail, String columnAlias, boolean mappedDataColumn) {
        CaseSourceProvenance provenance = record.sourceProvenance();
        if (provenance != null && "excel".equals(provenance.sourceType())) {
            Integer column = provenanceColumn(provenance, columnAlias, mappedDataColumn);
            return new DiagnosticException(DiagnosticCodes.TESTCASE_INVALID, "Test Case Resolution failed", detail,
                    provenance.sourceReference(), field, provenance.sheet(), provenance.row(), column,
                    null, null, "Correct the indicated Excel cell and retry Resolution.", null);
        }
        return invalid(definitionReference, "dataSource.records[" + record.index() + "].recordId", detail);
    }

    private Integer provenanceColumn(CaseSourceProvenance provenance, String alias, boolean mappedDataColumn) {
        Object rawColumns = provenance.metadata().get("columns");
        if (!(rawColumns instanceof Map<?,?>)) return null;
        Map<?,?> columns = (Map<?,?>) rawColumns;
        Object raw = mappedDataColumn
                ? ((columns.get("data") instanceof Map<?,?>) ? ((Map<?,?>) columns.get("data")).get(alias) : null)
                : ("caseId".equals(alias) ? columns.get("caseId")
                        : ((columns.get("data") instanceof Map<?,?>) ? ((Map<?,?>) columns.get("data")).get(alias) : null));
        return raw instanceof Number ? Integer.valueOf(((Number) raw).intValue()) : null;
    }

    private static String asciiFold(String value) {
        StringBuilder folded = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            folded.append(current >= 'A' && current <= 'Z' ? (char) (current + ('a' - 'A')) : current);
        }
        return folded.toString();
    }

    private static boolean validCaseId(String value) {
        return CASE_ID.matcher(value).matches() && !isReservedDeviceName(value);
    }

    private static boolean isReservedDeviceName(String value) {
        return RESERVED_DEVICE_NAME.matcher(value).matches();
    }

    private static List<String> stringList(Object value, String field) {
        if (value == null) return Collections.emptyList();
        if (!(value instanceof List<?>)) throw new IllegalArgumentException(field + " must be a list");
        List<String> result = new ArrayList<String>();
        for (Object item : (List<?>) value) result.add(string(item, field + " entry"));
        return result;
    }

    private static String optionalString(Object value) {
        if (value == null) return null;
        if (!(value instanceof String)) throw new IllegalArgumentException("Expected a string value");
        return (String) value;
    }

    private static String string(Object value, String field) {
        if (!(value instanceof String)) throw new IllegalArgumentException(field + " must be a string");
        return (String) value;
    }

    private static DiagnosticException schemaFailure(String sourceReference, Exception failure) {
        JsonSchemaVerifier.SchemaValidationException validation = JsonSchemaVerifier.SchemaValidationException.find(failure);
        DiagnosticException diagnostic = DiagnosticException.of(DiagnosticCodes.TESTCASE_INVALID,
                "Test Case Definition is invalid", validation == null ? "Definition does not match att-testcase/v1" : validation.getMessage(),
                "Correct the reported Definition field and retry Resolution.").withLocation(sourceReference, "definition", null, null, null, null, null);
        return validation == null ? diagnostic : diagnostic.withSchemaViolations(validation.structuredViolations());
    }

    private static String safeMessage(Throwable failure, String fallback) {
        if (failure == null || failure.getMessage() == null || failure.getMessage().trim().isEmpty()) return fallback;
        String message = att.security.SecretProtection.text(failure.getMessage());
        return message == null || message.trim().isEmpty() ? fallback : message;
    }

    private static DiagnosticException invalid(String sourceReference, String field, String detail) {
        return DiagnosticException.of(DiagnosticCodes.TESTCASE_INVALID, "Test Case Resolution failed", detail,
                "Correct the indicated Test Case Definition, Data Source, or Flow reference.")
                .withLocation(sourceReference, field, null, null, null, null, null);
    }

    private static String decodeUtf8(byte[] bytes, String sourceReference) {
        try {
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException failure) {
            throw invalid(sourceReference, "definition", "Test Case Definition source is not valid UTF-8");
        }
    }

    private static byte[] readBounded(Path file, int maximum, String label) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maximum, 8192));
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = input.read(buffer)) >= 0) {
                total += count;
                if (total > maximum) throw new IllegalArgumentException(label + " exceeds its size limit");
                output.write(buffer, 0, count);
            }
        }
        return output.toByteArray();
    }

}
