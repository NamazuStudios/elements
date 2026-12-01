package dev.getelements.elements.sdk.spi.guice.fixture.dependency.nameddependent;

import dev.getelements.elements.sdk.annotation.ElementServiceExport;
import dev.getelements.elements.sdk.annotation.ElementServiceImplementation;
import dev.getelements.elements.sdk.spi.guice.fixture.dependency.namedprovider.NamedDependencyTestService;
import jakarta.inject.Inject;
import jakarta.inject.Named;

@ElementServiceExport(NamedDependentTestService.class)
@ElementServiceImplementation
public class NamedDependentTestServiceImpl implements NamedDependentTestService {

    private final NamedDependencyTestService dependency;

    @Inject
    public NamedDependentTestServiceImpl(@Named("named") final NamedDependencyTestService dependency) {
        this.dependency = dependency;
    }

    @Override
    public String get() {
        return dependency.get();
    }

}
