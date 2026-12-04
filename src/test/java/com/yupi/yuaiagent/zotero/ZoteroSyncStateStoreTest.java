package com.yupi.yuaiagent.zotero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yupi.yuaiagent.rag.CloudBaseRdbClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 检查点的真实运维场景：服务启动时表还没建（降级内存），运维随后执行 DDL，
 * 要求不重启就能自动恢复持久化。早期实现把 persisted=false 永久短路，
 * 导致建表后状态页一直误报、重启丢失版本 —— 这里锁住修复后的行为。
 */
class ZoteroSyncStateStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private CloudBaseRdbClient rdb;
    private boolean tableMissing = true;
    private final List<String> writes = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = 200;
            String response = "[]";
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/exec-pgsql")) {
                if (tableMissing) {
                    status = 500;
                    response = "{\"error\":\"relation does not exist\"}";
                } else {
                    response = """
                            [{"library_version":3597,"last_sync_at":"2026-12-04T08:00:00Z",
                              "last_result":"ok:69"}]
                            """;
                }
            } else if ("POST".equals(exchange.getRequestMethod())) {
                writes.add(body);
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        rdb = new CloudBaseRdbClient(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rdb", "stub-key");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void 表不可用时降级内存且不抛异常() {
        ZoteroSyncStateStore store = new ZoteroSyncStateStore(rdb);
        assertEquals(0, store.load());
        assertFalse(store.persisted());
        store.save(100, "ok");
        assertTrue(writes.isEmpty(), "降级状态下不写表，避免反复报错");
    }

    @Test
    void 建表后无需重启即可恢复持久化检查点() throws Exception {
        ZoteroSyncStateStore store = new ZoteroSyncStateStore(rdb);
        store.load();
        assertFalse(store.persisted());

        tableMissing = false;
        assertEquals(3597, store.load(), "DDL 执行后应重新读到持久化版本");
        assertTrue(store.persisted());
        assertEquals("ok:69", store.snapshot().get("lastResult"));

        store.save(3600, "ok:2");
        assertEquals(1, writes.size());
        JsonNode row = MAPPER.readTree(writes.get(0)).get(0);
        assertEquals("zotero", row.path("id").asText());
        assertEquals(3600, row.path("library_version").asLong());
        assertEquals("ok:2", row.path("last_result").asText());
    }
}
