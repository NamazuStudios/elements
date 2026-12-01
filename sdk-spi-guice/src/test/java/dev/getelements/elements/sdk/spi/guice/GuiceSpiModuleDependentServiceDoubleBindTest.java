package dev.getelements.elements.sdk.spi.guice;

import com.google.inject.Guice;
import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.guice.GuiceServiceLocator;
import dev.getelements.elements.sdk.record.ElementServiceKey;
import dev.getelements.elements.sdk.spi.DefaultElementLoaderFactory;
import dev.getelements.elements.sdk.spi.RootElementRegistry;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.dependent.DependentTestService;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.provider.DependencyTestService;
import dev.getelements.elements.sdk.util.SimpleAttributes;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Regression coverage for issue #249: when the element registry resolves the same exporting parent more
 * than once (e.g. a deployment directory accumulating two unpacked copies of the same element across
 * redeploys, each loaded as its own Element generation), the dependent element's injector received the
 * parent's exported services from <b>both</b> copies. {@link GuiceSpiModule#bindDependentService} checked
 * {@code ownKeys.contains(key)} but never recorded the bound key, so the second resolution re-bound the
 * same key and the injector build failed with {@code BindingAlreadySet} -- on every retry, leaving the
 * stale generation serving.
 *
 * <p>The fix records the bound key (mirroring {@code bindAndExposeService}), so the first parent copy's
 * resolution wins and later duplicates are skipped.
 */
public class GuiceSpiModuleDependentServiceDoubleBindTest {

    private final DefaultElementLoaderFactory factory = new DefaultElementLoaderFactory();

    @Test
    public void duplicateParentCopiesDoNotDoubleBindDependentServices() {

        final var parent = new RootElementRegistry();

        final var providerRecord = factory.getElementRecordFromPackage(
                new SimpleAttributes(java.util.Map.of()),
                DependencyTestService.class.getPackage()
        );

        // Two copies of the same-named provider element: the stale-copy accumulation scenario. Distinct
        // instances (identity equality), so the registry holds both and the dependent's dependency
        // selector matches both.
        for (int i = 0; i < 2; i++) {
            final var providerInjector = Guice.createInjector(new GuiceSpiModule(parent, providerRecord));
            final var providerLocator = new GuiceServiceLocator();
            providerLocator.setInjector(providerInjector);
            final Element providerElement = new GuiceSdkElement(providerRecord, providerLocator, parent);
            parent.register(providerElement);
        }

        assertEquals(parent.stream().count(), 2, "both provider copies must be registered");

        final var dependentRecord = factory.getElementRecordFromPackage(
                new SimpleAttributes(java.util.Map.of()),
                DependentTestService.class.getPackage()
        );

        // Pre-fix: this injector build failed with CreationException/BindingAlreadySet on the second
        // parent resolution.
        final var dependentInjector = Guice.createInjector(new GuiceSpiModule(parent, dependentRecord));
        final var dependentLocator = new GuiceServiceLocator();
        dependentLocator.setInjector(dependentInjector);

        final var dependency = dependentLocator.findInstance(new ElementServiceKey<>(DependencyTestService.class, ""));
        assertTrue(dependency.isPresent(), "the dependent must resolve the parent's exported service");
        assertEquals(dependency.orElseThrow().get().get(), "provider");

    }

}
