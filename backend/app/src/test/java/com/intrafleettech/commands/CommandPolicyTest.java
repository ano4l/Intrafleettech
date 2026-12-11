package com.intrafleettech.commands;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommandPolicyTest {

    private final CommandPolicy policy = new CommandPolicy(List.of("getinfo", "getver", " GetParam ", "setparam", ""));

    @Test
    void anAllowedCommandIsTidiedAndPassed() {
        assertThat(policy.check("  GETINFO  ", false)).isEqualTo("getinfo");
        assertThat(policy.check("getparam 2004;2005", false)).isEqualTo("getparam 2004;2005");
        assertThat(policy.check("setparam 10005:120;10055:60", false)).isEqualTo("setparam 10005:120;10055:60");
        // The value keeps its case and spaces: it may be a host name or an APN.
        assertThat(policy.check("SetParam 2001:Internet.Example ", true)).isEqualTo("setparam 2001:Internet.Example");
        assertThat(policy.allowed()).containsExactlyInAnyOrder("getinfo", "getver", "getparam", "setparam");
    }

    @Test
    void anythingElseIsRefused() {
        for (String command : new String[]{null, "", "   ", "setdigout 1", "getinfoo", "get info", "lvcanopenalldoors",
                "getinfo\nsetdigout 1", "get\u0000info", "getparam", "setparam", "setparam abc", "setparam 2004",
                "setparam 10005:120;oops", "x".repeat(501)}) {
            assertThatThrownBy(() -> policy.check(command, true)).as(String.valueOf(command))
                    .isInstanceOf(CommandPolicy.Refused.class);
        }
    }

    @Test
    void connectionSettingsNeedAConfirmation() {
        for (String command : new String[]{"setparam 2001:apn", "setparam 2004:host", "setparam 10005:120; 2005:5027",
                "setparam 2000:1", "setparam 2099:1"}) {
            assertThatThrownBy(() -> policy.check(command, false)).as(command).isInstanceOf(CommandPolicy.Refused.class)
                    .hasMessageContaining("Confirm");
            assertThat(policy.check(command, true)).startsWith("setparam ");
        }
        assertThat(policy.check("setparam 1999:1;2100:1;20040:1", false)).isNotNull();
    }

    @Test
    void aWordTraccarWouldSendAsRawBytesCannotBeAllowed() {
        // Traccar sends text made only of pairs of hexadecimal digits as bytes, not as text.
        assertThatThrownBy(() -> new CommandPolicy(List.of("getinfo", "cafe"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CommandPolicy(List.of("set digout"))).isInstanceOf(IllegalArgumentException.class);
    }
}
