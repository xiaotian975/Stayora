package com.stayora.reserve.catalog;

import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

@Component
public class InternalConnector implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private final int port;

    public InternalConnector(@Value("${STAYORA_CATALOG_PORT:18183}") int port) {
        this.port = port;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        connector.setPort(port);
        factory.addAdditionalTomcatConnectors(connector);
    }
}
