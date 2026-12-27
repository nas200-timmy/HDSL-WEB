package org.hdsl.studio.asset;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Smart board rule evaluation (§5 关键点 5)：坏规则宁可空板，不可泄全库。 */
class SmartBoardTest {

    @Test
    void ruleBecomesWhereFragments() {
        StringBuilder sql = new StringBuilder("SELECT * FROM asset WHERE 1=1");
        List<Object> args = new ArrayList<>();
        SmartBoard.appendRule(
                "{\"q\":\"柴犬\",\"kind\":\"image\",\"favorite\":true,\"minRating\":3}",
                sql, args);
        String s = sql.toString();
        assertTrue(s.contains("LOWER(prompt) LIKE LOWER(?)"));
        assertTrue(s.contains("kind = ?"));
        assertTrue(s.contains("favorite = 1"));
        assertTrue(s.contains("rating >= ?"));
        assertEquals(4, args.size(), "q 两个占位 + kind + minRating；favorite 是字面量");
    }

    @Test
    void brokenRuleYieldsEmptyBoard() {
        StringBuilder sql = new StringBuilder("SELECT * FROM asset WHERE 1=1");
        List<Object> args = new ArrayList<>();
        SmartBoard.appendRule("{broken", sql, args);
        assertTrue(sql.toString().contains("1=0"), "坏规则宁可空板");
        assertTrue(args.isEmpty());
    }

    @Test
    void emptyRuleKeepsAll() {
        StringBuilder sql = new StringBuilder("SELECT * FROM asset WHERE 1=1");
        List<Object> args = new ArrayList<>();
        SmartBoard.appendRule("{}", sql, args);
        assertFalse(sql.toString().contains("1=0"));
        assertTrue(args.isEmpty());
    }
}
