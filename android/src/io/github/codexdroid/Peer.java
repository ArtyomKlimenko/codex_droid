package io.github.codexdroid;

import static io.github.codexdroid.DroidApp.str;

import android.util.Base64;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.*;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Locale;
import javax.net.ssl.*;
import org.json.JSONObject;

/** One IPv4 address and one explicitly verified PC certificate per installation. */
final class Peer {
  final String address;
  private final SSLSocketFactory factory;

  private Peer(String address, SSLSocketFactory factory) {
    this.address = address;
    this.factory = factory;
  }

  static String normalize(String value) throws Api.Error {
    String[] parts = value.trim().split(":", -1);
    String[] octets = parts[0].split("\\.", -1);
    if (parts.length <= 2 && octets.length == 4) {
      for (String part : octets) {
        if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255)
          throw new Api.Error(400, str(R.string.invalid_pc_ip));
      }
      int a = Integer.parseInt(octets[0]);
      int b = Integer.parseInt(octets[1]);
      boolean local =
          a == 10
              || a == 127
              || (a == 172 && b >= 16 && b <= 31)
              || (a == 192 && b == 168)
              || (a == 100 && b >= 64 && b < 128);
      String p = parts.length == 2 ? parts[1] : "18765";
      if (local
          && p.matches("[1-9][0-9]{3,4}")
          && Integer.parseInt(p) >= 1024
          && Integer.parseInt(p) <= 65535) return parts[0] + ":" + p;
    }
    throw new Api.Error(400, str(R.string.invalid_pc_address));
  }

  // The first handshake is deliberately rejected. No HTTP, code or device
  // credential is sent on this connection. The user must verify the fingerprint.
  private static final class Probe implements X509TrustManager {
    X509Certificate offered;

    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      throw new CertificateException("Client authentication unsupported");
    }

    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      if (chain != null && chain.length == 1) offered = chain[0];
      throw new CertificateException("Unpaired");
    }

    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }

  static JSONObject inspect(String value) throws Exception {
    String address = normalize(value);
    String[] pair = address.split(":");
    Probe probe = new Probe();
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(null, new TrustManager[] {probe}, null);
    try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket()) {
      socket.connect(new InetSocketAddress(pair[0], Integer.parseInt(pair[1])), 6500);
      socket.setSoTimeout(7000);
      try {
        socket.startHandshake();
        throw new CertificateException("Unverified connection");
      } catch (IOException expected) {
        if (probe.offered == null) throw expected;
      }
    }
    probe.offered.checkValidity();
    byte[] der = probe.offered.getEncoded();
    String hex = Api.hex(MessageDigest.getInstance("SHA-256").digest(der)).toUpperCase(Locale.ROOT);
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < 20; i += 4) {
      if (i > 0) text.append(' ');
      text.append(hex, i, i + 4);
    }
    return Api.obj(
        "address",
        address,
        "cert",
        Base64.encodeToString(der, Base64.NO_WRAP),
        "fingerprint",
        text.toString());
  }

  static Peer load(JSONObject info) throws Exception {
    String address = normalize(info.getString("address"));
    byte[] der = Base64.decode(info.getString("cert"), Base64.NO_WRAP);
    X509Certificate leaf =
        (X509Certificate)
            CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    if (leaf.getBasicConstraints() != -1)
      throw new CertificateException("Expected a leaf certificate");
    leaf.verify(leaf.getPublicKey());
    KeyStore onlyPC = KeyStore.getInstance(KeyStore.getDefaultType());
    onlyPC.load(null, null);
    onlyPC.setCertificateEntry("paired", leaf);
    TrustManagerFactory trust =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(onlyPC);
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(null, trust.getTrustManagers(), null);
    return new Peer(address, ctx.getSocketFactory());
  }

  HttpsURLConnection open(String op) throws IOException {
    URL url = new URL("https://" + address + "/v1/" + op);
    HttpsURLConnection c = (HttpsURLConnection) url.openConnection(Proxy.NO_PROXY);
    c.setSSLSocketFactory(factory);
    // Keep the system hostname verifier, including IP subjectAlternativeName validation.
    return c;
  }
}
