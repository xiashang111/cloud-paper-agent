package com.yupi.yuaiagent.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 校验论文检索相关 YAML 配置可被 Spring Boot 正常解析。
 *
 * <p>只做配置加载，不启动 ApplicationContext、不连接大模型或云端，
 * 因此不受 API Key 缺失影响。
 */
class PaperDiscoveryConfigTest {

    @Test
    void 主配置语法正确且论文检索配置项齐全() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("app", new ClassPathResource("application.yml"));
        assertFalse(sources.isEmpty(), "application.yml 必须能被解析");

        PropertySource<?> source = sources.get(0);
        assertEquals("https://api.openalex.org", source.getProperty("paper.discovery.openalex-base-url"));
        assertEquals("https://api.crossref.org", source.getProperty("paper.discovery.crossref-base-url"));
        assertEquals("6", String.valueOf(source.getProperty("paper.discovery.timeout-seconds")));
        assertEquals("5", String.valueOf(source.getProperty("paper.discovery.max-results")));

        // 可选环境变量必须带空默认值，保证 local profile（不导入 .env）下也能启动
        assertEquals("${PAPER_CONTACT:}", source.getProperty("paper.discovery.contact"));
        assertEquals("${OPENALEX_API_KEY:}", source.getProperty("paper.discovery.openalex-api-key"));
    }

    @Test
    void cloudbase配置文件语法正确() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("cloudbase",
                new ClassPathResource("application-cloudbase.yml"));
        assertFalse(sources.isEmpty(), "application-cloudbase.yml 必须能被解析");
        assertNotNull(sources.get(0).getProperty("cloudbase.rag.similarity-threshold"));
    }
}
