package att.resource;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;

class RetiredAuthoringInspectorApiTest {
    @Test void rawAuthoringReadMethodsAreRemovedFromPackageInspectors() {
        assertNoAuthoringReader(PackageResourceInspector.class);
        assertNoAuthoringReader(PackageConfigurationInspector.class);
    }

    private static void assertNoAuthoringReader(Class<?> inspector) {
        assertFalse(Arrays.stream(inspector.getDeclaredMethods())
                .map(Method::getName)
                .anyMatch(name -> name.startsWith("inspectAuthoring")),inspector.getName());
    }
}
