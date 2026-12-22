package dev.getelements.elements.sdk.spi.guice;

import com.google.inject.Guice;
import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.guice.GuiceServiceLocator;
import dev.getelements.elements.sdk.record.ElementServiceKey;
import dev.getelements.elements.sdk.spi.DefaultElementLoaderFactory;
import dev.getelements.elements.sdk.spi.RootElementRegistry;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.dependent.DependentTestService;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.dualdependent.DualDependentTestService;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.nameddependent.NamedDependentTestService;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.namedprovider.NamedDependencyTestService;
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

    /**
     * Same duplicate-parent-copies scenario as {@link #duplicateParentCopiesDoNotDoubleBindDependentServices()},
     * but with a <b>named</b> {@code @ElementServiceExport}: the dependent's {@code @ElementDependency} resolves
     * both parent copies, and {@code bindDependentService} forms a {@code Key} qualified with
     * {@code Names.named("named")} for each. Without the fix the second resolution re-binds the named key
     * ({@code BindingAlreadySet}); with it, the first copy wins and the named service is resolvable through the
     * dependent's {@link dev.getelements.elements.sdk.ServiceLocator} and injectable into its own services.
     */
    @Test
    public void duplicateParentCopiesDoNotDoubleBindNamedDependentServices() {

        final var parent = new RootElementRegistry();

        final var providerRecord = factory.getElementRecordFromPackage(
                new SimpleAttributes(java.util.Map.of()),
                NamedDependencyTestService.class.getPackage()
        );

        // Two copies of the same-named named-export provider: the stale-copy accumulation scenario.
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
                NamedDependentTestService.class.getPackage()
        );

        // Pre-fix: this injector build failed with CreationException/BindingAlreadySet on the named key.
        final var dependentInjector = Guice.createInjector(new GuiceSpiModule(parent, dependentRecord));
        final var dependentLocator = new GuiceServiceLocator();
        dependentLocator.setInjector(dependentInjector);

        final var named = dependentLocator.findInstance(new ElementServiceKey<>(NamedDependencyTestService.class, "named"));
        assertTrue(named.isPresent(), "the dependent must resolve the parent's named exported service");
        assertEquals(named.orElseThrow().get().get(), "named-provider");

        // The dependent's own service constructor-injects the parent's named export: proves the
        // dependent binding is consumable from the dependent's own Guice bindings, not just the locator.
        final var dependentService =
                dependentLocator.findInstance(new ElementServiceKey<>(NamedDependentTestService.class, ""));
        assertTrue(dependentService.isPresent(), "the dependent's own service must be resolvable");
        assertEquals(dependentService.orElseThrow().get().get(), "named-provider");

    }

    /**
     * The other double-resolution mechanism: a dependent declaring the <b>same</b>
     * {@code @ElementDependency} name twice. {@code ElementDependencyRecord.fromPackage} returns one record per
     * declaration, {@code GuiceSpiModule.configure} flatMaps each through {@code findDependencies} (which streams
     * every matching registry entry), and the single registered parent copy is resolved twice -- once per
     * declaration. Without the fix, the second {@code bindDependentService} re-binds the exported key and the
     * injector build fails with {@code BindingAlreadySet}; with it, the duplicate resolution is skipped.
     */
    @Test
    public void duplicateDependencyDeclarationsDoNotDoubleBindDependentServices() {

        final var parent = new RootElementRegistry();

        final var providerRecord = factory.getElementRecordFromPackage(
                new SimpleAttributes(java.util.Map.of()),
                DependencyTestService.class.getPackage()
        );

        // A single registered copy: the double resolution comes from the dependent's two identical
        // dependency declarations, not from duplicate registry entries.
        final var providerInjector = Guice.createInjector(new GuiceSpiModule(parent, providerRecord));
        final var providerLocator = new GuiceServiceLocator();
        providerLocator.setInjector(providerInjector);
        final Element providerElement = new GuiceSdkElement(providerRecord, providerLocator, parent);
        parent.register(providerElement);

        final var dependentRecord = factory.getElementRecordFromPackage(
                new SimpleAttributes(java.util.Map.of()),
                DualDependentTestService.class.getPackage()
        );

        assertEquals(dependentRecord.dependencies().size(), 2,
                "the dual fixture must declare the dependency twice for this test to be meaningful");

        // Pre-fix: this injector build failed with CreationException/BindingAlreadySet.
        final var dependentInjector = Guice.createInjector(new GuiceSpiModule(parent, dependentRecord));
        final var dependentLocator = new GuiceServiceLocator();
        dependentLocator.setInjector(dependentInjector);

        final var dependency = dependentLocator.findInstance(new ElementServiceKey<>(DependencyTestService.class, ""));
        assertTrue(dependency.isPresent(), "the dependent must resolve the parent's exported service");
        assertEquals(dependency.orElseThrow().get().get(), "provider");

        // The dual dependent's own service constructor-injects the parent's export: proves the binding
        // serves the dependent's own Guice bindings too.
        final var dependentService =
                dependentLocator.findInstance(new ElementServiceKey<>(DualDependentTestService.class, ""));
        assertTrue(dependentService.isPresent(), "the dependent's own service must be resolvable");
        assertEquals(dependentService.orElseThrow().get().get(), "provider");

    }

}
