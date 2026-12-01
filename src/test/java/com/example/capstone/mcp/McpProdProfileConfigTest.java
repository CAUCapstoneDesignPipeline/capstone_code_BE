package com.example.capstone.mcp;

import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

/** 운영(prod) 프로필은 MCP와 원격 OAuth를 켜고, 공개 주소는 운영 도메인이다(BE #166). */
class McpProdProfileConfigTest {

    @Test
    void prodProfileEnablesRemoteMcpOnProductionOrigin() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application-prod.yml"));
        Properties prod = yaml.getObject();
        assertThat(prod).isNotNull();
        assertThat(prod.getProperty("capstone.mcp.enabled")).isEqualTo("true");
        assertThat(prod.getProperty("capstone.mcp.write-enabled")).isEqualTo("true");
        assertThat(prod.getProperty("capstone.mcp.oauth.enabled")).isEqualTo("true");
        assertThat(prod.getProperty("capstone.mcp.oauth.public-url")).isEqualTo("https://capsnote.art");
        assertThat(prod.stringPropertyNames()).allMatch(name -> name.startsWith("capstone.mcp."));
        for (String limit : new String[] {"read-per-minute", "write-per-minute", "move-per-minute",
                "recommendation-per-ten-minutes"}) {
            assertThat(prod.getProperty("capstone.mcp.rate-limits." + limit)).as(limit).isEqualTo("0");
        }
    }
}
