package org.waveprotocol.box.server.authentication.email;

import com.google.common.net.InetAddresses;
import com.typesafe.config.Config;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

public final class PublicBaseUrlResolver {

  static final String DEFAULT_PUBLIC_HOST = "wave.example.test";

  private PublicBaseUrlResolver() {
  }

  public static String resolve(Config config) {
    String configuredUrl = readNonBlank(config, "core.public_url");
    if (isUsableAbsoluteUrl(configuredUrl)) {
      return stripQueryFragmentAndTrailingSlash(configuredUrl);
    }

    String configuredAddress = readFrontendAddress(config);
    String scheme = readFrontendScheme(config);
    return stripTrailingSlash(scheme + "://" + configuredAddress);
  }

  private static String readFrontendAddress(Config config) {
    String publicAddress = readNonBlank(config, "core.http_frontend_public_address");
    if (isUsableHostPort(publicAddress)) {
      return publicAddress;
    }
    if (config.hasPath("core.http_frontend_addresses")) {
      for (String raw : config.getStringList("core.http_frontend_addresses")) {
        if (raw != null && isUsableHostPort(raw.trim())) {
          return raw.trim();
        }
      }
    }
    String defaultAddress = readNonBlank(config, "core.default_http_frontend_address");
    if (isUsableHostPort(defaultAddress)) {
      return defaultAddress;
    }
    return DEFAULT_PUBLIC_HOST;
  }

  private static String readFrontendScheme(Config config) {
    boolean sslEnabled = config.hasPath("security.enable_ssl")
        && config.getBoolean("security.enable_ssl");
    return sslEnabled ? "https" : "http";
  }

  private static String readNonBlank(Config config, String path) {
    if (!config.hasPath(path)) {
      return null;
    }
    String value = config.getString(path);
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  static boolean isUsableAbsoluteUrl(String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    try {
      URI uri = URI.create(value);
      String host = uri.getHost();
      if (uri.getScheme() == null || host == null || host.isEmpty()) {
        return false;
      }
      return !isWildcardBindHost(host);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  static boolean isUsableHostPort(String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    return !isWildcardBindHost(hostFromHostPort(value));
  }

  static boolean isWildcardBindHost(String host) {
    if (host == null) {
      return true;
    }
    String normalized = host.trim().toLowerCase(Locale.ROOT);
    if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
      normalized = normalized.substring(1, normalized.length() - 1);
    }
    if ("*".equals(normalized)) {
      return true;
    }
    if (!InetAddresses.isInetAddress(normalized)) {
      return false;
    }
    try {
      InetAddress address = InetAddresses.forString(normalized);
      return address.isAnyLocalAddress();
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  static String hostFromHostPort(String value) {
    String s = value.trim();
    if (s.startsWith("[")) {
      int end = s.indexOf(']');
      if (end > 0) {
        return s.substring(1, end);
      }
    }
    long colonCount = s.chars().filter(ch -> ch == ':').count();
    if (colonCount == 1) {
      return s.substring(0, s.indexOf(':'));
    }
    return s;
  }

  static String stripQueryFragmentAndTrailingSlash(String value) {
    URI uri = URI.create(value);
    try {
      URI cleaned = new URI(
          uri.getScheme(),
          uri.getUserInfo(),
          uri.getHost(),
          uri.getPort(),
          uri.getPath(),
          null,
          null);
      return stripTrailingSlash(cleaned.toString());
    } catch (URISyntaxException e) {
      String withoutFragment = value.split("#", 2)[0];
      return stripTrailingSlash(withoutFragment.split("\\?", 2)[0]);
    }
  }

  private static String stripTrailingSlash(String value) {
    if (value.endsWith("/")) {
      return value.substring(0, value.length() - 1);
    }
    return value;
  }
}
