package com.codeforgelabs.docgrid;

import com.codeforgelabs.docgrid.storage.PublishedResult;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PublishedResultTests {
    private static final String SHA = "a".repeat(64);
    @Test void acceptsValidDescriptor() {
        var result = new PublishedResult("result", 1, SHA);
        assertThat(result.key()).isEqualTo("result");
        assertThat(result.sizeBytes()).isEqualTo(1);
        assertThat(result.sha256()).isEqualTo(SHA);
    }
    @Test void rejectsNullKey() { reject(null, 1, SHA); }
    @Test void rejectsBlankKey() { reject("", 1, SHA); reject("  ", 1, SHA); }
    @Test void rejectsNonpositiveSize() { reject("result", 0, SHA); reject("result", -1, SHA); }
    @Test void acceptsMaximumSize() {
        assertThat(new PublishedResult("result", 8388608L, SHA).sizeBytes()).isEqualTo(8388608L);
    }
    @Test void rejectsOversize() { reject("result", 8388609L, SHA); reject("result", Long.MAX_VALUE, SHA); }
    @Test void rejectsNullChecksum() { reject("result", 1, null); }
    @Test void rejectsWrongChecksumLength() { reject("result", 1, "a".repeat(63)); reject("result", 1, "a".repeat(65)); }
    @Test void rejectsNonHexChecksum() { reject("result", 1, "g".repeat(64)); }
    @Test void rejectsUppercaseChecksum() { reject("result", 1, "A".repeat(64)); }
    private static void reject(String key, long size, String sha) {
        assertThatIllegalArgumentException().isThrownBy(() -> new PublishedResult(key, size, sha));
    }
}
