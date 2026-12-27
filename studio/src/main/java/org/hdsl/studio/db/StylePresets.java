package org.hdsl.studio.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLException;
import java.util.List;

/**
 * 内置二次元风格/角色卡预设（docs/studio.md §2.3/§4.3）。
 *
 * <p>预设落库时 {@code builtin = 1}：可停用、可改内容，但不可删除。id 固定，
 * 升级只补缺（仅插入缺失主键），用户停用过的预设不会被重新启用，
 * 用户改过的内容也不会被覆盖。
 *
 * <p>参考「AI 娘设定板」的做法：三视图 + 表情 + 服装 + 道具的横版设定板、
 * 1:1 像素精度、缺失细节按角色设定合理补全推定。
 */
public final class StylePresets {

    /** 一条内置预设；kind 目前只有 style（角色卡由用户从素材建卡）。 */
    public record Preset(String id, String kind, String name, String description,
                         String positive, String negative, String defaultSize,
                         String defaultQuality) {}

    private StylePresets() {}

    public static final List<Preset> ALL = List.of(
            new Preset(
                    "preset-anime-sheet",
                    "style",
                    "二次元设定板",
                    "AI 娘设定板式横版角色设定稿：三视图、表情、服装、道具一次出全。",
                    "二次元角色设定板，同一角色的正面/侧面/背面三视图横向排列，全身站姿，"
                            + "另含 8 种表情头像、4 套服装展示、7 件道具陈列，横版拼板排版，"
                            + "1:1 像素精度与像素级对齐，纯色浅灰背景，标注线与引线清晰，"
                            + "设计稿分区明确，缺失细节按角色设定合理补全推定，赛璐璐上色，"
                            + "干净线稿，均匀棚拍光，高完成度",
                    "3D 渲染感，油光皮肤，写实毛孔，多格拼贴，文字水印，照片背景，"
                            + "复杂背景，透视不一致，角色走形，比例错误，裁切肢体",
                    "1536x1024",
                    "final"),
            new Preset(
                    "preset-official-portrait",
                    "style",
                    "官方立绘",
                    "干净的单角色全身官方立绘，适合做角色主视觉与宣发图。",
                    "官方角色立绘，全身站立，正面视角，角色居中，赛璐璐上色，干净线稿，"
                            + "纯色背景，清晰轮廓，均匀打光，高完成度，无遮挡，"
                            + "服装与发型细节完整",
                    "3D 渲染感，油光皮肤，写实毛孔，多格拼贴，文字水印，复杂背景，"
                            + "裁切肢体，透视错误，人物变形",
                    "1024x1536",
                    "final"),
            new Preset(
                    "preset-chibi",
                    "style",
                    "Q 版",
                    "二头身、圆润可爱的 Q 版角色，适合表情包与周边。",
                    "Q 版角色，二头身，圆润造型，大眼睛，短肢，厚涂高光，明亮配色，"
                            + "纯色背景，全身，可爱表情，干净轮廓，软萌质感",
                    "写实比例，长腿，细长身材，油光皮肤，3D 渲染感，多格拼贴，"
                            + "文字水印，复杂背景，恐怖表情",
                    "1024x1024",
                    "final"),
            new Preset(
                    "preset-character-anchor",
                    "style",
                    "角色卡锚定",
                    "以参考图主体为锚，只换姿势与场景，保持角色特征一致。",
                    "以参考图主体为角色锚点，保持发型、瞳色、服装与配饰完全一致，"
                            + "仅更换姿势与场景，同一角色，稳定面部特征，全身，"
                            + "细节与参考图一致，自然光影",
                    "换脸，发型改变，瞳色改变，服装改变，角色不一致，3D 渲染感，"
                            + "油光皮肤，多格拼贴，文字水印，特征漂移",
                    "1024x1536",
                    "final"));

    /** 幂等播种：只补缺失的预设，不覆盖用户改过的内容或启用状态。 */
    static void seed(Connection conn) throws SQLException {
        String sql = """
                INSERT INTO style_profile(
                    id, project_id, name, description, prompt_fragment, negative_fragment,
                    refs_json, params_override_json, aliases_json, appearance,
                    default_size, default_quality, enabled, builtin, created_at)
                VALUES(?, NULL, ?, ?, ?, ?, '[]', '{}', '[]', '', ?, ?, 1, 1, ?)
                """;
        for (Preset preset : ALL) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, preset.id());
                ps.setString(2, preset.name());
                ps.setString(3, preset.description());
                ps.setString(4, preset.positive());
                ps.setString(5, preset.negative());
                ps.setString(6, preset.defaultSize());
                ps.setString(7, preset.defaultQuality());
                ps.setLong(8, System.currentTimeMillis());
                ps.executeUpdate();
            } catch (SQLIntegrityConstraintViolationException ignored) {
                // 主键已存在：不覆盖用户改过的内容或停用状态
            }
        }
    }
}
