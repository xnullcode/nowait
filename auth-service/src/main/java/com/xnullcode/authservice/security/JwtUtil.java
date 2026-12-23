package com.xnullcode.authservice.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Date;
import java.util.Set;

@Component
public class JwtUtil {

    public static final String SCOPE_KIOSK = "KIOSK";
    public static final String SCOPE_ORDERS = "ORDERS";
    public static final String SCOPE_ADMIN = "ADMIN";
    public static final Set<String> VALID_SCOPES = Set.of(SCOPE_KIOSK, SCOPE_ORDERS, SCOPE_ADMIN);

    @Value("${jwt.private-key}")
    private String privateKeyStr;

    @Value("${jwt.public-key}")
    private String publicKeyStr;

    @Value("${jwt.expiration:86400000}")
    private long expiration;

    // Short-lived TTL for elevated panel tokens (default: 30 minutes)
    @Value("${jwt.panel-expiration:1800000}")
    private long panelExpiration;

    private PrivateKey privateKey;
    private PublicKey publicKey;

    public JwtUtil() {}

    public JwtUtil(PrivateKey privateKey, PublicKey publicKey, long expiration, long panelExpiration) {
        this.privateKey = privateKey;
        this.publicKey = publicKey;
        this.expiration = expiration;
        this.panelExpiration = panelExpiration;
    }

    @PostConstruct
    public void init() throws Exception {
        if (this.privateKey != null && this.publicKey != null) {
            return;
        }
        if (privateKeyStr == null || privateKeyStr.isBlank()) {
            throw new IllegalStateException("JWT_PRIVATE_KEY environment variable (jwt.private-key) is required");
        }
        if (publicKeyStr == null || publicKeyStr.isBlank()) {
            throw new IllegalStateException("JWT_PUBLIC_KEY environment variable (jwt.public-key) is required");
        }
        String privKeyPEM = privateKeyStr
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        byte[] encodedPriv = Base64.getDecoder().decode(privKeyPEM);
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        this.privateKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(encodedPriv));

        String pubKeyPEM = publicKeyStr
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        byte[] encodedPub = Base64.getDecoder().decode(pubKeyPEM);
        this.publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(encodedPub));
    }

    public static boolean isValidScope(String scope) {
        return scope != null && VALID_SCOPES.contains(scope);
    }

    public String generateToken(Long userId, String username, String scope, long ttlMs) {
        if (!isValidScope(scope)) {
            throw new IllegalArgumentException("Invalid JWT scope: " + scope);
        }
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject(username)
                .claim("userId", userId)
                .claim("scope", scope)
                .issuedAt(new Date(now))
                .expiration(new Date(now + ttlMs))
                .signWith(privateKey, Jwts.SIG.RS256)
                .compact();
    }

    public String generateToken(Long userId, String username, String scope) {
        return generateToken(userId, username, scope, expiration);
    }

    public String generatePanelToken(Long userId, String username, String scope) {
        return generateToken(userId, username, scope, panelExpiration);
    }

    public long getPanelExpiration() {
        return panelExpiration;
    }

    public Claims extractAllClaims(String token) {
        return Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public String extractUsername(String token) {
        return extractAllClaims(token).getSubject();
    }

    public Long extractUserId(String token) {
        return extractAllClaims(token).get("userId", Long.class);
    }

    public String extractScope(String token) {
        return extractAllClaims(token).get("scope", String.class);
    }

    public boolean validateToken(String token, String username) {
        Claims claims = extractAllClaims(token);
        String extractedUsername = claims.getSubject();
        String scope = claims.get("scope", String.class);
        return extractedUsername != null
                && extractedUsername.equals(username)
                && isValidScope(scope)
                && !claims.getExpiration().before(new Date());
    }
}
