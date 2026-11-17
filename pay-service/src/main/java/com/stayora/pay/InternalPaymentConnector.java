package com.stayora.pay;

import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

@Component
class InternalPaymentConnector implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private final int port;

    InternalPaymentConnector(@Value("${STAYORA_PAY_INTERNAL_PORT:18184}") int port) {
        this.port = port;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        connector.setPort(port);
        factory.addAdditionalTomcatConnectors(connector);
    }
}
