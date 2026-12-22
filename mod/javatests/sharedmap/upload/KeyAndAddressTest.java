package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class KeyAndAddressTest {
  private static final String SECRET = "a_-".repeat(14) + "Z";

  @Test
  void keys() {
    assertTrue(Key.parse("smk_abcd2345_" + SECRET).isPresent());
    assertTrue(Key.parse("smk_abcd2345_short").isEmpty());
    assertTrue(Key.parse("").isEmpty());
  }

  @Test
  void theGroupsCode() {
    var group = Key.parse("smg_" + SECRET).orElseThrow();
    assertTrue(group.isGroup());
    assertTrue(Key.parse("smg_short").isEmpty());
    assertEquals("smg_••••••••", group.forPlayer("Alex").toString(), "nothing of it is shown");
    assertEquals(Optional.of("Alex"), JsonMapServer.playerOf(group.forPlayer("Alex")));
    assertEquals(Optional.empty(), JsonMapServer.playerOf(group.forPlayer("Al ex\r\nX: y")));
    var own = Key.parse("smk_abcd2345_" + SECRET).orElseThrow();
    assertEquals(Optional.empty(), JsonMapServer.playerOf(own.forPlayer("Alex")), "its own name");
  }

  @Test
  void keysAreNeverShown() {
    String typed = "smk_abcd2345_" + SECRET;
    for (String shown :
        new String[] {
          new Key(typed).toString(),
          Key.masked(typed),
          Key.masked(typed + "x"),
          Settings.DEFAULT.withKey(typed).toString()
        }) {
      assertFalse(shown.contains(SECRET.substring(0, 6)), shown);
    }
    assertEquals("", Key.masked(""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://map.bitcru.sh",
        " map.bitcru.sh/ ",
        "http://127.0.0.1:8080",
        "http://localhost",
        "HTTPS://a.workers.dev/map"
      })
  void addressesAKeyMayGoTo(String typed) {
    assertTrue(ServerAddress.parse(typed).isPresent());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://map.bitcru.sh",
        "http://127.0.0.1.evil.example",
        "http://localhost@evil.example",
        "ftp://x",
        "",
        "https://",
        "http://127.0.0.2",
        "https://a/?key=1",
        "https://a b"
      })
  void addressesItMayNot(String typed) {
    assertTrue(ServerAddress.parse(typed).isEmpty());
  }
}
