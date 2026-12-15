package io.camunda.connector.sandbox.substrate.adapter;

import java.io.IOException;
import java.io.StringWriter;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaMiscPEMGenerator;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/** Test CAs, leaf certificates and PEM encodings. */
final class TestPki {

  private TestPki() {}

  static String pem(Object object) throws IOException {
    StringWriter out = new StringWriter();
    try (JcaPEMWriter writer = new JcaPEMWriter(out)) {
      writer.writeObject(object instanceof X509Certificate c ? new JcaMiscPEMGenerator(c) : object);
    }
    return out.toString();
  }

  static String pkcs8(Issued issued) throws Exception {
    return pem(new JcaPKCS8Generator(issued.keys().getPrivate(), null).generate()) + pem(issued.certificate());
  }

  static String sec1(Issued issued) throws Exception {
    // Shaped like Go's x509.MarshalECPrivateKey: "EC PRIVATE KEY" with the named curve and the public key.
    var key = (java.security.interfaces.ECPrivateKey) issued.keys().getPrivate();
    var publicKey = org.bouncycastle.asn1.x509.SubjectPublicKeyInfo.getInstance(
        issued.keys().getPublic().getEncoded()).getPublicKeyData();
    var sec1 = new org.bouncycastle.asn1.sec.ECPrivateKey(256, key.getS(), publicKey,
        org.bouncycastle.asn1.sec.SECObjectIdentifiers.secp256r1);
    StringWriter out = new StringWriter();
    try (var writer = new org.bouncycastle.util.io.pem.PemWriter(out)) {
      writer.writeObject(new org.bouncycastle.util.io.pem.PemObject("EC PRIVATE KEY", sec1.getEncoded()));
    }
    return out + pem(issued.certificate());
  }

  record Issued(KeyPair keys, X509Certificate certificate) {}

  static final class Ca {
    final KeyPair keys;
    final X509Certificate certificate;
    final X500Name name;
    private long serial = 1;

    private final String signatureAlgorithm;

    /** A CA with an ECDSA P-256 key. */
    Ca(String commonName) throws Exception {
      this(commonName, false);
    }

    /** A CA with an Ed25519 key if {@code ed25519}, as Substrate's servicedns signer uses, else ECDSA P-256. */
    Ca(String commonName, boolean ed25519) throws Exception {
      keys = ed25519 ? KeyPairGenerator.getInstance("Ed25519").generateKeyPair() : ecKeys();
      signatureAlgorithm = ed25519 ? "Ed25519" : "SHA256withECDSA";
      name = new X500Name("CN=" + commonName);
      var builder = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(serial++), from(), until(), name,
          keys.getPublic());
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
      certificate = sign(builder);
    }

    Issued issue(String commonName, String dnsName) throws Exception {
      KeyPair leaf = ecKeys();
      var builder = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(serial++), from(), until(),
          new X500Name("CN=" + commonName), leaf.getPublic());
      if (dnsName != null) {
        builder.addExtension(Extension.subjectAlternativeName, false,
            new GeneralNames(new GeneralName(GeneralName.dNSName, dnsName)));
      }
      return new Issued(leaf, sign(builder));
    }

    private X509Certificate sign(JcaX509v3CertificateBuilder builder) throws Exception {
      return new JcaX509CertificateConverter().getCertificate(
          builder.build(new JcaContentSignerBuilder(signatureAlgorithm).build(keys.getPrivate())));
    }

    private static KeyPair ecKeys() throws Exception {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      generator.initialize(new ECGenParameterSpec("secp256r1"));
      return generator.generateKeyPair();
    }

    private static Date from() {
      return Date.from(Instant.now().minus(1, ChronoUnit.HOURS));
    }

    private static Date until() {
      return Date.from(Instant.now().plus(1, ChronoUnit.DAYS));
    }
  }
}
