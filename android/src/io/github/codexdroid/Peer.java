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

/** A pinned self-signed PC certificate for an explicit Android address. */
final class Peer {
  final String address;
  private final Endpoint endpoint;
  private final SSLSocketFactory factory;
  private final PublicKey key;

  private Peer(Endpoint endpoint, SSLSocketFactory factory, PublicKey key) {
    this.endpoint = endpoint;
    address = endpoint.address;
    this.factory = factory;
    this.key = key;
  }

  private static Endpoint parse(String value) throws Api.Error {
    try {
      return Endpoint.parse(value);
    } catch (IllegalArgumentException ex) {
      throw new Api.Error(400, str(R.string.invalid_pc_address));
    }
  }

  boolean samePC(Peer other) {
    return MessageDigest.isEqual(key.getEncoded(), other.key.getEncoded());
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
    Endpoint endpoint = parse(value);
    Probe probe = new Probe();
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(null, new TrustManager[] {probe}, null);
    try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket()) {
      socket.connect(new InetSocketAddress(endpoint.host, endpoint.port), 6500);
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
        endpoint.address,
        "cert",
        Base64.encodeToString(der, Base64.NO_WRAP),
        "fingerprint",
        text.toString());
  }

  static Peer load(JSONObject info) throws Exception {
    Endpoint endpoint = parse(info.getString("address"));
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
    return new Peer(endpoint, ctx.getSocketFactory(), leaf.getPublicKey());
  }

  HttpsURLConnection open(String op) throws IOException {
    URL url = new URL("https://" + endpoint.authority + "/v1/" + op);
    HttpsURLConnection c = (HttpsURLConnection) url.openConnection(Proxy.NO_PROXY);
    c.setSSLSocketFactory(factory);
    // Keep the system hostname verifier, including IP and DNS subjectAlternativeName checks.
    return c;
  }
}
