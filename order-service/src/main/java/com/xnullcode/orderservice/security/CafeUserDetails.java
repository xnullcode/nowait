package com.xnullcode.orderservice.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;

public class CafeUserDetails implements UserDetails {

    private final Long id;
    private final String username;
    private final String scope;
    private final Collection<? extends GrantedAuthority> authorities;

    public CafeUserDetails(Long id, String username, String scope) {
        if (scope == null || scope.isBlank()) {
            throw new IllegalArgumentException("JWT scope is required");
        }
        this.id = id;
        this.username = username;
        this.scope = scope;
        this.authorities = List.of(new SimpleGrantedAuthority("ROLE_" + scope));
    }

    public Long getId() {
        return id;
    }

    public String getScope() {
        return scope;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities;
    }

    @Override
    public String getPassword() {
        return null; // Not needed after authentication
    }

    @Override
    public String getUsername() {
        return username;
    }

    @Override
    public boolean isAccountNonExpired() { return true; }
    @Override
    public boolean isAccountNonLocked() { return true; }
    @Override
    public boolean isCredentialsNonExpired() { return true; }
    @Override
    public boolean isEnabled() { return true; }
}
