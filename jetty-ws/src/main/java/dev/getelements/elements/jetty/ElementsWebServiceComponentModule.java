package dev.getelements.elements.jetty;

import com.google.inject.PrivateModule;
import dev.getelements.elements.deployment.jetty.loader.JakartaRsLoader;
import dev.getelements.elements.deployment.jetty.loader.JakartaWebsocketLoader;
import dev.getelements.elements.deployment.jetty.loader.StaticContentLoader;
import org.eclipse.jetty.server.Handler;

import java.util.Collection;
import java.util.List;

import static com.google.inject.name.Names.named;
import static java.util.stream.Collectors.toUnmodifiableList;


public class ElementsWebServiceComponentModule extends PrivateModule {

    private final List<ElementsWebServiceComponent> elementsWebServiceComponents;

    private final ClusterMode clusterMode;

    public ElementsWebServiceComponentModule() {
        this(ClusterMode.external, List.of(ElementsWebServiceComponent.values()));
    }

    public ElementsWebServiceComponentModule(final Collection<ElementsWebServiceComponent> elementsWebServiceComponents) {
        this(ClusterMode.external, elementsWebServiceComponents);
    }

    public ElementsWebServiceComponentModule(final ClusterMode clusterMode,
                                             final Collection<ElementsWebServiceComponent> elementsWebServiceComponents) {
        this.clusterMode = clusterMode;
        this.elementsWebServiceComponents = elementsWebServiceComponents
            .stream()
            .sorted()
            .collect(toUnmodifiableList());
    }

    @Override
    protected void configure() {

        expose(Handler.class);

        // Installs all the components for the core system.
        install(new ElementsServletContextModule(clusterMode));
        install(new ElementsServletModule(elementsWebServiceComponents));

        // Exposes all the handlers for the core system.
        expose(Handler.class);
        expose(Handler.Sequence.class).annotatedWith(named(JakartaRsLoader. HANDLER_SEQUENCE));
        expose(Handler.Sequence.class).annotatedWith(named(JakartaWebsocketLoader.HANDLER_SEQUENCE));
        expose(Handler.Sequence.class).annotatedWith(named(StaticContentLoader.HANDLER_SEQUENCE));

    }

}
