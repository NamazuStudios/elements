
@ElementDefinition(recursive = true)
@ElementService(
        value = RemoteEchoService.class,
        implementation = @ElementServiceImplementation(StandardRemoteEchoService.class)
)
package dev.getelements.elements.sdk.test.element.remote;

import dev.getelements.elements.sdk.annotation.ElementDefinition;
import dev.getelements.elements.sdk.annotation.ElementService;
import dev.getelements.elements.sdk.annotation.ElementServiceImplementation;
