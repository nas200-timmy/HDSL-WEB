/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.web.brand;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The registry-document parsing behind the brand version picker.
class BrandCatalogTest {

    /// OpenCode publishes over twelve thousand CI tags for a few hundred real
    /// releases; only strict `x.y.z` versions may reach the picker.
    @Test
    void snapshotAndCiNoiseNeverReachThePicker() {
        String body = """
                {"name":"opencode-ai","dist-tags":{"latest":"1.18.35"},
                 "versions":{
                   "0.0.0-snapshot-proxy-202512080622":{},
                   "0.0.0-ci-202601291809":{},
                   "0.0.0-next-202606270058":{},
                   "0.0.0-tui-v2-202606261840":{},
                   "1.0.142":{}, "1.1.4":{}, "1.18.34":{}, "1.18.35":{},
                   "1.9.0":{}, "2.10.0":{}, "2.9.0":{}
                 }}""";

        BrandCatalog.Snapshot snapshot = BrandCatalog.parse(body);

        assertEquals(List.of("2.10.0", "2.9.0", "1.18.35", "1.18.34", "1.9.0", "1.1.4", "1.0.142"),
                snapshot.versions());
        assertEquals("1.18.35", snapshot.latest());
    }

    @Test
    void numericOrderingBeatsStringOrdering() {
        String body = """
                {"dist-tags":{"latest":"2.10.0"},
                 "versions":{"2.9.0":{},"2.10.0":{},"10.0.0":{},"1.2.3":{}}}""";

        BrandCatalog.Snapshot snapshot = BrandCatalog.parse(body);

        assertEquals(List.of("10.0.0", "2.10.0", "2.9.0", "1.2.3"), snapshot.versions());
        assertEquals("2.10.0", snapshot.latest());
    }

    @Test
    void aLatestTagPointingAtNoiseFallsBackToTheNewestCleanVersion() {
        String body = """
                {"dist-tags":{"latest":"0.0.0-dev-202610080611"},
                 "versions":{"0.0.0-dev-202610080611":{},"2.1.1":{},"2.0.2":{}}}""";

        BrandCatalog.Snapshot snapshot = BrandCatalog.parse(body);

        assertEquals(List.of("2.1.1", "2.0.2"), snapshot.versions());
        assertEquals("2.1.1", snapshot.latest());
    }

    @Test
    void timestampBuildNumbersSortWithoutOverflowingInt() {
        String body = """
                {"dist-tags":{"latest":"0.180.0"},
                 "versions":{"0.1.2504161551":{},"0.1.2505291658":{},"0.180.0":{},"0.9.9999999999":{}}}""";

        BrandCatalog.Snapshot snapshot = BrandCatalog.parse(body);

        assertEquals(List.of("0.180.0", "0.9.9999999999", "0.1.2505291658", "0.1.2504161551"),
                snapshot.versions());
        assertEquals("0.180.0", snapshot.latest());
    }

    @Test
    void garbageYieldsAnEmptySnapshot() {
        assertTrue(BrandCatalog.parse("not json").versions().isEmpty());
        assertTrue(BrandCatalog.parse("{}").versions().isEmpty());
        assertTrue(BrandCatalog.parse("{\"versions\":{}}").versions().isEmpty());
    }

    /// GitHub brands list versions from `/repos/<slug>/tags`: release tags
    /// carry a `v` prefix, and a repo may tag non-releases (the engine,
    /// nightlies) that must not reach the picker.
    @Test
    void githubTagsBecomeCleanVersionsNewestFirst() {
        String body = """
                [{"name":"v0.2.1","commit":{"sha":"49795f9"},"zipball_url":"https://…"},
                 {"name":"v0.2.0","commit":{"sha":"aaaa111"},"zipball_url":"https://…"},
                 {"name":"engine-v2.8.4-cw.2","commit":{"sha":"cccc333"}},
                 {"name":"v0.10.0","commit":{"sha":"dddd444"}},
                 {"name":"v0.9.0","commit":{"sha":"eeee555"}},
                 {"name":"nightly","commit":{"sha":"ffff666"}}]""";

        BrandCatalog.Snapshot snapshot = BrandCatalog.parseGitHubTags(body);

        assertEquals(List.of("0.10.0", "0.9.0", "0.2.1", "0.2.0"), snapshot.versions());
        assertEquals("0.10.0", snapshot.latest());
    }

    /// Octop 的 beta 后缀不能靠 GitHub 返回顺序：`1.0.3b7` 必须稳定排在
    /// `1.0.3b1` 前面，发布版 `1.0.2` 也必须新于自己的 beta `1.0.2b9`。
    @Test
    void octopBetaSuffixesOrderNewestFirstRegardlessOfApiOrder() {
        String body = """
                [{"name":"v1.0.3b1"},{"name":"v1.0.3b7"},
                 {"name":"v1.0.2"},{"name":"v1.0.2b9"}]""";

        BrandCatalog.Snapshot snapshot = BrandCatalog.parseGitHubTags(body, "v",
                Brand.OCTOP::isReleaseVersion);

        assertEquals("1.0.3b7", snapshot.latest());
        assertEquals(List.of("1.0.3b7", "1.0.3b1", "1.0.2", "1.0.2b9"), snapshot.versions());
    }

    /// npm 品牌只按 `x.y.z` 过滤，版本策略更窄的品牌要在展示层再收一次：
    /// Grok Build 只放 1.x，而 npmmirror 的 `latest` 还停在 0.1.4——照搬它
    /// 就会把用户预选到过滤本来要挡掉的那个版本。
    @Test
    void npmBrandsApplyTheirOwnReleasePolicyAndKeepLatestOnlyIfItSurvives() {
        BrandCatalog.Snapshot grok = BrandCatalog.applyDisplayRules(Brand.GROK,
                List.of("1.0.101", "1.0.100", "0.1.4"), "0.1.4");
        assertEquals(List.of("1.0.101", "1.0.100"), grok.versions());
        assertEquals("1.0.101", grok.latest());

        BrandCatalog.Snapshot kimi = BrandCatalog.applyDisplayRules(Brand.KIMI,
                List.of("2.1.1", "2.1.0"), "2.1.0");
        assertEquals("2.1.0", kimi.latest());
        assertEquals(2, kimi.versions().size());

        BrandCatalog.Snapshot pi = BrandCatalog.applyDisplayRules(Brand.PI_WEB,
                List.of("1.10.0", "1.4.0", "next"), "1.10.0");
        assertEquals(List.of("1.10.0", "1.4.0"), pi.versions(),
                "Pi lists every published SDK release without a pairing whitelist");
        assertEquals("1.10.0", pi.latest());
    }

    @Test
    void githubTagsWithoutACleanTagYieldAnEmptySnapshot() {
        assertTrue(BrandCatalog.parseGitHubTags("[{\"name\":\"nightly\"}]").versions().isEmpty());
        assertTrue(BrandCatalog.parseGitHubTags("").versions().isEmpty());
        assertTrue(BrandCatalog.parseGitHubTags("{\"message\":\"Not Found\"}").versions().isEmpty());
    }

    @org.junit.jupiter.api.Test
    void opencodeDisplayRulesOfferOnly26PlusAndLatest30Legacy() {
        List<String> input = new java.util.ArrayList<>(List.of("2.6.7", "2.5.1", "2.4.0", "2.0.1"));
        for (int i = 0; i < 45; i++) input.add("1.19." + (45 - i)); // 45 legacy 1.x versions
        input.sort((a, b) -> {
            String[] x = a.split("\\."), y = b.split("\\.");
            for (int i = 0; i < 3; i++) {
                int c = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
                if (c != 0) return -c;
            }
            return 0;
        });
        BrandCatalog.Snapshot snap = BrandCatalog.applyDisplayRules(Brand.OPENCODE, input, "2.6.7");
        assertTrue(snap.versions().contains("2.6.7"));
        assertTrue(!snap.versions().contains("2.5.1"));
        assertTrue(!snap.versions().contains("2.4.0"));
        long legacyCount = snap.versions().stream().filter(v -> v.startsWith("1.")).count();
        assertEquals(30, legacyCount, "only newest 30 of 1.x retained");
        assertEquals("2.6.7", snap.latest());
    }
}