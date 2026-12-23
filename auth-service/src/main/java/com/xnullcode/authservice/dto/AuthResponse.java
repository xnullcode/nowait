package com.xnullcode.authservice.dto;

public class AuthResponse {
    private String token;
    private String cafeName;
    private boolean hasAdminPasscode;
    private boolean hasOrderPasscode;
    private String scope;

    public AuthResponse(String token, String cafeName) {
        this(token, cafeName, false, false, null);
    }

    public AuthResponse(String token, String cafeName, boolean hasAdminPasscode, boolean hasOrderPasscode, String scope) {
        this.token = token;
        this.cafeName = cafeName;
        this.hasAdminPasscode = hasAdminPasscode;
        this.hasOrderPasscode = hasOrderPasscode;
        this.scope = scope;
    }

    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public String getCafeName() { return cafeName; }
    public void setCafeName(String cafeName) { this.cafeName = cafeName; }
    public boolean isHasAdminPasscode() { return hasAdminPasscode; }
    public void setHasAdminPasscode(boolean hasAdminPasscode) { this.hasAdminPasscode = hasAdminPasscode; }
    public boolean isHasOrderPasscode() { return hasOrderPasscode; }
    public void setHasOrderPasscode(boolean hasOrderPasscode) { this.hasOrderPasscode = hasOrderPasscode; }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
}
