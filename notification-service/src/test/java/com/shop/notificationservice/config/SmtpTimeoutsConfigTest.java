package com.shop.notificationservice.config;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SmtpTimeoutsConfigTest {

    @Test
    void smtpConnectReadAndWriteTimeoutsAreBounded() throws Exception {
        Map<String, Object> smtp = smtpProperties();
        for (String key : new String[] {"connectiontimeout", "timeout", "writetimeout"}) {
            assertThat(smtp).containsKey(key);
            String value = String.valueOf(smtp.get(key));
            assertThat(value).matches(".*:\\d+\\}$");
            int bound = Integer.parseInt(value.replaceAll(".*:(\\d+)\\}$", "$1"));
            assertThat(bound).isBetween(1000, 30000);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> smtpProperties() throws Exception {
        try (InputStream in = SmtpTimeoutsConfigTest.class.getResourceAsStream("/application.yml")) {
            Map<String, Object> node = new Yaml().load(in);
            for (String key : "spring.mail.properties.mail.smtp".split("\\.")) {
                node = (Map<String, Object>) node.get(key);
                assertThat(node).isNotNull();
            }
            return node;
        }
    }
}
