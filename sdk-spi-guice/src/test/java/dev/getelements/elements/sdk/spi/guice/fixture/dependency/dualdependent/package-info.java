@ElementDefinition("dependency-dependent-dual")
// Two declarations of the SAME dependency name: both resolve the single registered parent copy, so
// GuiceSpiModule.bindDependentService runs twice for the same exported key. Without the #249 fix
// (recording bound keys in ownKeys) the second resolution re-binds the key and the injector build
// fails with BindingAlreadySet.
@ElementDependency("dependency-provider")
@ElementDependency("dependency-provider")
package dev.getelements.elements.sdk.spi.guice.fixture.dependency.dualdependent;

import dev.getelements.elements.sdk.annotation.ElementDefinition;
import dev.getelements.elements.sdk.annotation.ElementDependency;
