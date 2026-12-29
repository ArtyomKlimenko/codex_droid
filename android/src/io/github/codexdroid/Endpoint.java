package io.github.codexdroid;

import java.util.Locale;

/** Plain addresses are private IPv4. Only explicit HTTPS addresses select a TCP relay. */
final class Endpoint {
  static final int LIMIT = 267;
  final String address, authority, host;
  final int port;
  final boolean relay;

  private Endpoint(String host, int port, boolean relay) {
    this.host = host;
    this.port = port;
    this.relay = relay;
    authority = host + ":" + port;
    address = (relay ? "https://" : "") + authority;
  }

  static Endpoint parse(String value) {
    String raw = value.trim();
    boolean remote = raw.startsWith("https://");
    if (raw.length() > LIMIT) throw new IllegalArgumentException();
    String[] pair = (remote ? raw.substring(8) : raw).split(":", -1);
    if (pair.length > 2 || (remote && pair.length != 2)) throw new IllegalArgumentException();
    String portText = pair.length == 1 ? "18765" : pair[1];
    if (!portText.matches("[1-9][0-9]{2,4}")) throw new IllegalArgumentException();
    int port = Integer.parseInt(portText);
    if ((port < 1024 && !(remote && port == 443)) || port > 65535)
      throw new IllegalArgumentException();
    String host = pair[0];
    String[] labels = host.split("\\.", -1);
    if (remote
        && host.length() <= 253
        && labels.length >= 2
        && labels[labels.length - 1].matches("[A-Za-z]+")) {
      for (String part : labels)
        if (!part.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"))
          throw new IllegalArgumentException();
      return new Endpoint(host.toLowerCase(Locale.ROOT), port, true);
    }
    if (labels.length != 4) throw new IllegalArgumentException();
    for (String part : labels) {
      if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255)
        throw new IllegalArgumentException();
    }
    int a = Integer.parseInt(labels[0]), b = Integer.parseInt(labels[1]);
    boolean local =
        a == 10
            || a == 127
            || (a == 172 && b >= 16 && b <= 31)
            || (a == 192 && b == 168)
            || (a == 100 && b >= 64 && b < 128);
    if (remote ? (a == 0 || a >= 224 || a == 169 && b == 254) : !local)
      throw new IllegalArgumentException();
    return new Endpoint(host, port, remote);
  }
}
