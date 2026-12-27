package org.hdsl.studio.prompt;

import java.sql.PreparedStatement;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.hdsl.studio.db.Db;

/**
 * 内置中文场景模板（docs/studio.md §9.6）：预设尺寸 + 风格片段 + 文案提示。
 * `{需求}` 是用户输入的占位。启动时幂等写入（固定 id，已存在则不覆盖）。
 */
public final class BuiltinPrompts {

    private BuiltinPrompts() {}

    private record T(String id, String scene, String name, String size, String fragment,
                     String hint) {}

    private static final T[] TEMPLATES = {
        new T("builtin:xhs-cover", "小红书封面", "种草封面", "864x1152",
                "小红书风格封面，{需求}，高饱和度，干净背景，杂志式排版，标题文字醒目清晰",
                "写上主题和想突出的卖点"),
        new T("builtin:dy-cover", "抖音封面", "视频封面", "720x1280",
                "短视频封面，{需求}，强对比，主体居中放大，视觉冲击力强，文字大而清晰",
                "一句话说清这条视频看什么"),
        new T("builtin:wechat-banner", "公众号头图", "文章头图", "1280x720",
                "公众号文章头图，{需求}，横版宽幅，留白克制，文字区在左侧，商务简洁",
                "文章标题或主题"),
        new T("builtin:eshop-main", "电商主图", "商品主图", "1024x1024",
                "电商商品主图，{需求}，纯色干净背景，产品居中，影棚布光，高细节质感",
                "商品名称与卖点"),
        new T("builtin:poster", "海报", "活动海报", "864x1152",
                "活动海报，{需求}，主视觉居中，层次分明的排版，中文标题大字，印刷质感",
                "活动主题、时间、地点"),
        new T("builtin:wallpaper", "手机壁纸", "壁纸", "720x1280",
                "手机壁纸，{需求}，竖构图，主体在中下部（顶部留空给时间小组件），氛围感",
                "想要的画面氛围"),
        new T("builtin:avatar", "头像", "头像", "1024x1024",
                "头像，{需求}，面部特写居中，简洁背景，光线柔和",
                "人物/角色特征"),
        new T("builtin:bili-cover", "B 站封面", "视频封面", "1280x720",
                "B 站视频封面，{需求}，横版，主体突出，撞色配色，标题文字占左上",
                "视频主题"),
    };

    public static void seed(Db db) throws SQLException {
        long now = System.currentTimeMillis();
        db.writeLock().lock();
        String sql = "INSERT INTO prompt_template(id, scene, name, body, builtin,"
                + " created_at) VALUES(?,?,?,?,1,?)";
        try {
            for (T t : TEMPLATES) {
                String body = "{\"size\":\"" + t.size() + "\",\"hint\":\""
                        + t.hint().replace("\"", "\\\"") + "\",\"fragment\":\""
                        + t.fragment().replace("\"", "\\\"") + "\"}";
                try (PreparedStatement ps = db.conn().prepareStatement(sql)) {
                    ps.setString(1, t.id());
                    ps.setString(2, t.scene());
                    ps.setString(3, t.name());
                    ps.setString(4, body);
                    ps.setLong(5, now);
                    ps.executeUpdate();
                } catch (SQLIntegrityConstraintViolationException ignored) {
                    // 已存在：跳过，不覆盖
                }
            }
        } finally {
            db.writeLock().unlock();
        }
    }

    public static boolean seeded(Db db) throws SQLException {
        try (PreparedStatement ps = db.conn().prepareStatement(
                "SELECT COUNT(*) FROM prompt_template WHERE builtin = 1");
                ResultSet rs = ps.executeQuery()) {
            return rs.next() && rs.getInt(1) >= TEMPLATES.length;
        }
    }
}
