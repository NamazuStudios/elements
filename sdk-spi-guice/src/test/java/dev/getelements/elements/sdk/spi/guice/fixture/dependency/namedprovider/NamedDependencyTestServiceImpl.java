package dev.getelements.elements.sdk.spi.guice.fixture.dependency.namedprovider;

import dev.getelements.elements.sdk.annotation.ElementServiceExport;
import dev.getelements.elements.sdk.annotation.ElementServiceImplementation;

@ElementServiceExport(value = NamedDependencyTestService.class, name = "named")
@ElementServiceImplementation
public class NamedDependencyTestServiceImpl implements NamedDependencyTestService {

    @Override
    public String get() {
        return "named-provider";
    }

}
