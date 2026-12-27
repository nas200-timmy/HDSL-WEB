package org.hdsl.studio.asset;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;

/**
 * Smart board rule evaluation (docs/studio.md §5 关键点 5): a smart board is a
 * saved search — rule_json like {"q":"柴犬","kind":"image","favorite":true,
 * "minRating":3} becomes WHERE fragments. Membership is never materialized.
 */
public final class SmartBoard {

    private SmartBoard() {}

    public static void appendRule(String ruleJson, StringBuilder sql, List<Object> args) {
        JsonObject rule;
        try {
            rule = JsonParser.parseString(ruleJson).getAsJsonObject();
        } catch (Exception e) {
            sql.append(" AND 1=0"); // 坏规则宁可空板，不可泄全库
            return;
        }
        if (rule.has("q") && !rule.get("q").getAsString().isBlank()) {
            sql.append(" AND (LOWER(prompt) LIKE LOWER(?) OR LOWER(tags_json) LIKE LOWER(?))");
            args.add("%" + rule.get("q").getAsString() + "%");
            args.add("%" + rule.get("q").getAsString() + "%");
        }
        if (rule.has("kind") && !rule.get("kind").getAsString().isBlank()) {
            sql.append(" AND kind = ?");
            args.add(rule.get("kind").getAsString());
        }
        if (rule.has("favorite") && rule.get("favorite").getAsBoolean()) {
            sql.append(" AND favorite = 1");
        }
        if (rule.has("minRating") && rule.get("minRating").getAsInt() > 0) {
            sql.append(" AND rating >= ?");
            args.add(rule.get("minRating").getAsInt());
        }
        if (rule.has("color") && !rule.get("color").getAsString().isBlank()) {
            sql.append(" AND dominant_color = ?");
            args.add(rule.get("color").getAsString());
        }
    }
}
