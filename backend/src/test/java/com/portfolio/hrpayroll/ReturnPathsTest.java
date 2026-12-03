package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.hostedauth.ReturnPaths;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReturnPathsTest {
    @Test
    void sameOriginRelativePathsAreKept() {
        for (String ok : List.of("/", "/payroll", "/payroll/runs?month=2026-11", "/a/b-c_d.e/f?x=1&y=2#top", "/%E2%9C%93")) {
            assertThat(ReturnPaths.sanitize(ok)).as(ok).isEqualTo(ok);
        }
    }

    @Test
    void everythingElseBecomesTheDefault() {
        for (String bad : List.of("", "payroll", "//evil.example", "///evil.example", "/\\evil.example", "\\\\evil.example", "https://evil.example/",
                "http://evil.example", "javascript:alert(1)", "/redirect:https://evil", "/a:b", "/a b", "/a\tb", "/a\r\nSet-Cookie: x=y", "/a%0d%0ax",
                "/%2f%2fevil.example", "/%2Fevil", "/%5cevil", "/../admin", "/a/../b", "/a/./b", "/%2e%2e/b", "/a/%2E%2E", "/\u00e9", "/" + "a".repeat(400))) {
            assertThat(ReturnPaths.sanitize(bad)).as(bad).isEqualTo("/");
        }
        assertThat(ReturnPaths.sanitize(null)).isEqualTo("/");
    }
}
