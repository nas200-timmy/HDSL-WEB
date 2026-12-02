package org.hdsl.studio.http;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.hdsl.studio.agent.Tool;
import org.hdsl.studio.db.Db;
import org.jetbrains.annotations.Nullable;

/**
 * 会话默认媒体模型的可变句柄。ChatServlet 每轮对话创建一个，交给
 * {@link Tool.ToolContext}；media_model 工具通过它把选择写回 conversation 表，
 * 同一轮 agent 循环里的后续工具立即读到新值。
 */
public final class ConversationMediaSession implements Tool.MediaSession {

    private final Db db;
    private final String conversationId;
    private @Nullable String provider;
    private @Nullable String model;

    public ConversationMediaSession(Db db, String conversationId,
                                    @Nullable String provider, @Nullable String model) {
        this.db = db;
        this.conversationId = conversationId;
        this.provider = provider;
        this.model = model;
    }

    @Override
    public @Nullable String conversationId() {
        return conversationId;
    }

    @Override
    public @Nullable String provider() {
        return provider;
    }

    @Override
    public @Nullable String model() {
        return model;
    }

    @Override
    public void updateMedia(String provider, String model) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "UPDATE conversation SET media_provider = ?, media_model = ?, updated_at = ?"
                        + " WHERE id = ?")) {
            ps.setString(1, provider);
            ps.setString(2, model);
            ps.setLong(3, System.currentTimeMillis());
            ps.setString(4, conversationId);
            ps.executeUpdate();
        }
        this.provider = provider;
        this.model = model;
    }
}
