package com.yupi.yuaiagent.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 基于 CloudBase PG 的持久化会话记忆，替代容器内存的 InMemoryChatMemoryRepository。
 *
 * <p>云托管容器无状态、可随时重建和多实例，内存记忆会随重启丢失或多实例间不一致。
 * 这里把每个会话的消息窗口整体存到 {@code public.chat_messages}，通过
 * {@code (conversation_id, app, seq)} 唯一索引保证顺序与幂等。
 *
 * <p>Spring AI 的 {@code MessageWindowChatMemory} 每次 {@code saveAll} 传的是
 * <b>裁剪后的完整消息窗口</b>（不是增量），因此实现采用「先删后插」的整体覆盖语义，
 * 与 InMemoryChatMemoryRepository 的 Map.put 行为一致。
 *
 * <p>通道约束：删除/写入走 PostgREST，查询走 exec-pgsql 只读参数化 SQL。
 */
public class PgChatMemoryRepository implements ChatMemoryRepository {

    private static final Logger log = LoggerFactory.getLogger(PgChatMemoryRepository.class);
    private static final String SELECT_MESSAGES_SQL = """
            SELECT message_type, content
            FROM public.chat_messages
            WHERE conversation_id = $1::text AND app = $2::text
            ORDER BY seq
            """;

    private static final String SELECT_CONVERSATIONS_SQL = """
            SELECT DISTINCT conversation_id
            FROM public.chat_messages
            WHERE app = $1::text
            ORDER BY conversation_id
            """;

    private final CloudBaseRdbClient rdb;
    /** 应用标识来自 AppProfile.id，不同应用的多轮记忆在 chat_messages 里天然隔离。 */
    private final String app;

    public PgChatMemoryRepository(CloudBaseRdbClient rdb) {
        this(rdb, "paper");
    }

    public PgChatMemoryRepository(CloudBaseRdbClient rdb, String app) {
        this.rdb = rdb;
        this.app = (app == null || app.isBlank()) ? "paper" : app.trim();
    }

    @Override
    public List<String> findConversationIds() {
        try {
            JsonNode rows = rdb.sql(SELECT_CONVERSATIONS_SQL, List.<Object>of(app));
            List<String> ids = new ArrayList<>();
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    ids.add(row.path("conversation_id").asText(""));
                }
            }
            return ids;
        } catch (Exception e) {
            // 记忆读取失败不应让整轮对话失败：返回空窗口，等价于新会话
            log.warn("[paper-memory] 读取会话列表失败，按空处理: {}", e.toString());
            return List.of();
        }
    }

    @Override
    public List<Message> findByConversationId(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        try {
            JsonNode rows = rdb.sql(SELECT_MESSAGES_SQL,
                    List.<Object>of(normalizeId(conversationId), app));
            List<Message> messages = new ArrayList<>();
            if (rows == null || !rows.isArray()) {
                return messages;
            }
            for (JsonNode row : rows) {
                Message message = restore(row.path("message_type").asText(""),
                        row.path("content").asText(""));
                if (message != null) {
                    messages.add(message);
                }
            }
            return messages;
        } catch (Exception e) {
            log.warn("[paper-memory] 读取会话 {} 失败，按新会话处理: {}", conversationId, e.toString());
            return List.of();
        }
    }

    @Override
    public void saveAll(String conversationId, List<Message> messages) {
        if (conversationId == null || conversationId.isBlank() || messages == null) {
            return;
        }
        String id = normalizeId(conversationId);
        try {
            // 全量覆盖：先清掉旧窗口，再按新顺序写入
            String query = CloudBaseRdbClient.eq("conversation_id", id)
                    + "&" + CloudBaseRdbClient.eq("app", app);
            rdb.rest("chat_messages", "DELETE", query, null);

            if (messages.isEmpty()) {
                return;
            }
            ArrayNode rows = rdb.mapper().createArrayNode();
            int seq = 0;
            for (Message message : messages) {
                if (message == null) {
                    continue;
                }
                ObjectNode row = rows.addObject();
                row.put("conversation_id", id);
                row.put("app", app);
                row.put("message_type", message.getMessageType().getValue().toUpperCase());
                row.put("content", message.getText() == null ? "" : message.getText());
                row.put("seq", seq++);
            }
            if (rows.isEmpty()) {
                return;
            }
            rdb.rest("chat_messages", "POST", null, rows.toString());
        } catch (Exception e) {
            // 记忆写失败不能中断对话：本轮仍可正常回答，只是下次不记得
            log.warn("[paper-memory] 保存会话 {} 失败（不影响本轮回答）: {}", id, e.toString());
        }
    }

    @Override
    public void deleteByConversationId(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        try {
            String query = CloudBaseRdbClient.eq("conversation_id", normalizeId(conversationId))
                    + "&" + CloudBaseRdbClient.eq("app", app);
            rdb.rest("chat_messages", "DELETE", query, null);
        } catch (Exception e) {
            log.warn("[paper-memory] 删除会话失败: {}", e.toString());
        }
    }

    /**
     * 会话 ID 由前端生成，可能带特殊字符。PostgREST 过滤串里用 URL 编码后仍可能
     * 遇到引号/逗号等边界情况，这里统一收敛到安全字符集，避免破坏查询串。
     */
    private static String normalizeId(String raw) {
        return raw.trim().replaceAll("[^A-Za-z0-9_.\\-]", "_");
    }

    /**
     * 工具响应消息（TOOL）没有简单的文本构造器；论文助手的工具结果只作为上下文参考，
     * 按文本降级恢复即可，不重建 ToolResponse 结构。
     */
    private static Message restore(String type, String text) {
        return switch (type) {
            case "USER" -> new UserMessage(text);
            case "ASSISTANT" -> new AssistantMessage(text);
            case "SYSTEM" -> new SystemMessage(text);
            case "TOOL" -> new AssistantMessage(text);
            default -> null;
        };
    }
}
