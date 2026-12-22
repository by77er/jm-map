package sharedmap.upload;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import sharedmap.format.WorldCode;

/**
 * What the player chose. The address and key are as typed, so that a mistake can be shown and
 * corrected.
 *
 * @param switchedOff servers and Realms the player doesn't want on the map, though it accepts them
 * @param shareLocation whether to put a marker of where the player is on the map
 * @param diskLimitMb the most that unsent chunks may take on disk
 * @param uploadLimitKb the most to send in a second, on average; 0 for no limit
 */
public record Settings(
    String address,
    String key,
    Set<WorldCode> switchedOff,
    boolean shareLocation,
    int diskLimitMb,
    int uploadLimitKb) {
  public static final Settings DEFAULT =
      new Settings("https://map.bitcru.sh", "", Set.of(), true, 64, 0);
  private static final int MOST_DISK_MB = 1024;

  public Settings {
    address = address.isBlank() ? "https://map.bitcru.sh" : address.strip();
    key = key.strip();
    switchedOff = Set.copyOf(switchedOff);
    diskLimitMb = Math.clamp(diskLimitMb, 1, MOST_DISK_MB);
    uploadLimitKb = Math.max(0, uploadLimitKb);
  }

  public Optional<ServerAddress> parsedAddress() {
    return ServerAddress.parse(address);
  }

  Optional<Key> parsedKey() {
    return Key.parse(key);
  }

  long diskLimitBytes() {
    return diskLimitMb * 1024L * 1024L;
  }

  public Settings withAddress(String changed) {
    return new Settings(changed, key, switchedOff, shareLocation, diskLimitMb, uploadLimitKb);
  }

  public Settings withKey(String changed) {
    return new Settings(address, changed, switchedOff, shareLocation, diskLimitMb, uploadLimitKb);
  }

  public boolean isOn(WorldCode server) {
    return !switchedOff.contains(server);
  }

  public Settings withServer(WorldCode server, boolean on) {
    Set<WorldCode> off = new HashSet<>(switchedOff);
    if (on) {
      off.remove(server);
    } else {
      off.add(server);
    }
    return new Settings(address, key, off, shareLocation, diskLimitMb, uploadLimitKb);
  }

  public Settings withShareLocation(boolean changed) {
    return new Settings(address, key, switchedOff, changed, diskLimitMb, uploadLimitKb);
  }

  public Settings withDiskLimitMb(int changed) {
    return new Settings(address, key, switchedOff, shareLocation, changed, uploadLimitKb);
  }

  public Settings withUploadLimitKb(int changed) {
    return new Settings(address, key, switchedOff, shareLocation, diskLimitMb, changed);
  }

  @Override
  public String toString() {
    return "Settings[" + address + ", key " + Key.masked(key) + "]";
  }
}
