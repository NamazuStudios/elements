package dev.getelements.elements.jetty;

import com.google.inject.name.Named;
import dev.getelements.elements.sdk.deployment.ElementContainerService;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.cluster.id.InstanceId;
import jakarta.inject.Inject;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Server;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;

/**
 * Created by patricktwohig on 6/16/15.
 */
public class ElementsWebServices implements Runnable {

    public static final String MAIN_HANDLER = "dev.getelements.elements.jetty.handler.main";

    private static final Logger logger = LoggerFactory.getLogger(ElementsWebServices.class);

    private Server server;

    private InstanceId instanceId;

    private ElementRuntimeService elementRuntimeService;

    private ElementContainerService elementContainerService;

    public void start() {

        getElementRuntimeService().start();

        try {
            getServer().start();
        } catch (Exception ex) {
            logger.error("Caught exception starting server.", ex);
            throw new RuntimeException(ex);
        }

    }

    public void stop() {

        logger.info("Stopping Elements...");

        try {
            getServer().stop();
        } catch (Exception ex) {
            logger.error("Caught exception stopping Elements instance.", ex);
        } finally {
            getElementRuntimeService().stop();
        }

        logger.info("Elements stopped.");

    }

    @Override
    public void run() {
        start();

        try {
            getServer().join();
        } catch (InterruptedException ex) {
            logger.info("Interrupted.  Stopping instance.", ex);
            stop();
        }

    }

    public Server getServer() {
        return server;
    }

    @Inject
    public void setServer(final Server server) {
        this.server = server;
    }

    public InstanceId getInstanceId() {
        return instanceId;
    }

    @Inject
    public void setInstanceId(final InstanceId instanceId) {
        this.instanceId = instanceId;
    }

    public ElementRuntimeService getElementRuntimeService() {
        return elementRuntimeService;
    }

    @Inject
    public void setElementRuntimeService(final ElementRuntimeService elementRuntimeService) {
        this.elementRuntimeService = elementRuntimeService;
    }

    public ElementContainerService getElementContainerService() {
        return elementContainerService;
    }

    @Inject
    public void setElementContainerService(final ElementContainerService elementContainerService) {
        this.elementContainerService = elementContainerService;
    }

}
