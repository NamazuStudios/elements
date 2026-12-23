package dev.getelements.elements.sdk.spi.guice.fixture.dependency.dualdependent;

import dev.getelements.elements.sdk.annotation.ElementServiceExport;
import dev.getelements.elements.sdk.annotation.ElementServiceImplementation;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.provider.DependencyTestService;
import jakarta.inject.Inject;

@ElementServiceExport(DualDependentTestService.class)
@ElementServiceImplementation
public class DualDependentTestServiceImpl implements DualDependentTestService {

    private final DependencyTestService dependency;

    @Inject
    public DualDependentTestServiceImpl(final DependencyTestService dependency) {
        this.dependency = dependency;
    }

    @Override
    public String get() {
        return dependency.get();
    }

}
