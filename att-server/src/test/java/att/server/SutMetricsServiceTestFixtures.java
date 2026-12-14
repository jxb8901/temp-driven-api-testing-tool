package att.server;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Validates and installs definition fixtures for runtime collection tests.
 * It writes the legacy catalog format only as a test fixture so restart tests
 * exercise the retained reader. Production authoring and catalog writing are retired.
 */
final class SutMetricsServiceTestFixtures {
    private SutMetricsServiceTestFixtures() {}

    static Map<String, Object> installSource(SutMetricsService service, Map<String, Object> submitted) throws Exception {
        Map<String, Object> validated = invoke(service, "validateSource",
                new Class<?>[]{Map.class, boolean.class}, submitted, true);
        install(service, "sources", validated, false);
        return invoke(service, "sourceView", new Class<?>[]{Map.class, boolean.class}, validated, true);
    }

    static Map<String, Object> installMetricSource(SutMetricsService service, Map<String, Object> submitted) throws Exception {
        Map<String, Object> validated = invoke(service, "validateMetricSource", new Class<?>[]{Map.class}, submitted);
        install(service, "metricSources", validated, true);
        return new LinkedHashMap<>(validated);
    }

    static Map<String, Object> installGroup(SutMetricsService service, Map<String, Object> submitted) throws Exception {
        Map<String, Object> validated = invoke(service, "validateGroup", new Class<?>[]{Map.class}, submitted);
        install(service, "metricGroups", validated, true);
        return new LinkedHashMap<>(validated);
    }

    static Map<String, Object> installProfile(SutMetricsService service, Map<String, Object> submitted) throws Exception {
        Map<String, Object> validated = invoke(service, "validateProfile", new Class<?>[]{Map.class}, submitted);
        install(service, "profiles", validated, true);
        return invoke(service, "profileView", new Class<?>[]{Map.class, boolean.class}, validated, true);
    }

    @SuppressWarnings("unchecked")
    private static void install(SutMetricsService service, String fieldName, Map<String, Object> value,
                               boolean validateReferences) throws Exception {
        Field field = SutMetricsService.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        Map<String, Map<String, Object>> prior = (Map<String, Map<String, Object>>) field.get(service);
        Map<String, Map<String, Object>> updated = new LinkedHashMap<>(prior);
        updated.put(String.valueOf(value.get("id")), value);
        field.set(service, updated);
        try {
            if (validateReferences) {
                invoke(service, "validateProfileGraph", new Class<?>[]{});
                invoke(service, "validateProfileReferences", new Class<?>[]{});
            }
            writeLegacyCatalogFixture(service);
        } catch (Exception | Error failure) {
            field.set(service, prior);
            throw failure;
        }
    }

    @SuppressWarnings("unchecked")
    private static void writeLegacyCatalogFixture(SutMetricsService service) throws Exception {
        Path path = (Path) field("catalogPath").get(service);
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("schemaVersion", "att-sut-metrics-catalog/v1");
        catalog.put("sources", new ArrayList<>(((Map<String, Map<String, Object>>) field("sources").get(service)).values()));
        catalog.put("metricSources", new ArrayList<>(((Map<String, Map<String, Object>>) field("metricSources").get(service)).values()));
        catalog.put("groups", new ArrayList<>(((Map<String, Map<String, Object>>) field("metricGroups").get(service)).values()));
        catalog.put("profiles", new ArrayList<>(((Map<String, Map<String, Object>>) field("profiles").get(service)).values()));
        Files.createDirectories(path.getParent());
        Files.writeString(path, ServerRuntime.JSON.writeValueAsString(catalog), StandardCharsets.UTF_8);
    }

    private static Field field(String name) throws Exception {
        Field field = SutMetricsService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    private static <T> T invoke(SutMetricsService service, String name, Class<?>[] parameterTypes,
                                Object... arguments) throws Exception {
        Method method = SutMetricsService.class.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        try {
            return (T) method.invoke(service, arguments);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException(cause);
        }
    }
}
