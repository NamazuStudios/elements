package dev.getelements.elements.jetty;

import com.google.inject.Guice;
import dev.getelements.elements.deployment.jetty.guice.JettySdkElementModule;
import dev.getelements.elements.sdk.SystemVersion;
import dev.getelements.elements.sdk.guice.GuiceStages;
import dev.getelements.elements.service.version.BuildPropertiesVersionService;
import joptsimple.OptionException;
import joptsimple.OptionParser;
import joptsimple.OptionSet;
import joptsimple.OptionSpec;

public class ElementsMain {

    private static final OptionParser optionParser = new OptionParser();

    private static final OptionSpec<Void> helpOptionSpec = optionParser
            .accepts("help", "Prints Help.")
            .forHelp();

    private static final OptionSpec<ElementsWebServiceComponent> servicesOptionSpec = optionParser
            .accepts("web-service", "Specifies all web services to run.")
            .withRequiredArg()
            .ofType(ElementsWebServiceComponent.class)
            .defaultsTo(ElementsWebServiceComponent.values())
            .ofType(ElementsWebServiceComponent.class);

    private static final OptionSpec<ClusterMode> modeOptionSpec = optionParser
            .accepts("mode", "Cluster launch mode: external (default) is today's behavior plus a cluster "
                    + "client; worker additionally serves the /cluster/v1 endpoint.")
            .withRequiredArg()
            .ofType(ClusterMode.class)
            .defaultsTo(ClusterMode.external);

    public static void main(final String[] args) throws Exception {
        try {

            final var options = optionParser.parse(args);

            if (options.has(helpOptionSpec)) {
                optionParser.printHelpOn(System.out);
            } else {
                run(options);
            }

        } catch (OptionException ex) {
            System.out.println(ex.getMessage());
            optionParser.printHelpOn(System.out);
            System.exit(1);
        }
    }

    private static void run(final OptionSet options) {

        SystemVersion.CURRENT.logVersion();

        final var services = servicesOptionSpec.values(options);
        final var mode = modeOptionSpec.values(options).get(0);

        final var injector = Guice.createInjector(
                GuiceStages.get(),
                new JettyServerModule(),
                new ElementsCoreModule(mode),
                new JettySdkElementModule(),
                new ElementsWebServiceComponentModule(mode, services)
        );

        final var elements = injector.getInstance(ElementsWebServices.class);

        try {
            elements.start();
            elements.run();
        } finally {
            elements.stop();
        }

    }

}
