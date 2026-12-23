package com.xnullcode.orderservice.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.KeyFactory;
import java.security.PublicKey;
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

    @Value("${jwt.public-key}")
    private String publicKeyStr;

    private PublicKey publicKey;

    public JwtUtil() {}

    public JwtUtil(PublicKey publicKey) {
        this.publicKey = publicKey;
    }

    @PostConstruct
    public void init() throws Exception {
        if (this.publicKey != null) {
            return;
        }
        String pubKeyPEM = publicKeyStr
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        byte[] encodedPub = Base64.getDecoder().decode(pubKeyPEM);
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        this.publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(encodedPub));
    }

    public static boolean isValidScope(String scope) {
        return scope != null && VALID_SCOPES.contains(scope);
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
