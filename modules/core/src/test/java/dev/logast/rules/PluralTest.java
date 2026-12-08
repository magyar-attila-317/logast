package dev.logast.rules;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PluralTest {
    @Test
    void englishPlurals() {
        assertThat(StateChangeRules.plural("menu category")).isEqualTo("menu categories");
        assertThat(StateChangeRules.plural("kds ticket")).isEqualTo("kds tickets");
        assertThat(StateChangeRules.plural("tax box")).isEqualTo("tax boxes");
        assertThat(StateChangeRules.plural("payment day")).isEqualTo("payment days");
        assertThat(StateChangeRules.plural("items")).isEqualTo("items");
    }
}
