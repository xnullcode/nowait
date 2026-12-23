package com.xnullcode.authservice.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

@Entity
@Table(name = "users")
public class User {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true, nullable = false)
    private String username;

    @JsonIgnore
    @Column(nullable = false)
    private String password;

    @Column(nullable = false)
    private String cafeName;

    @JsonIgnore
    @Column
    private String adminPasscode;

    @JsonIgnore
    @Column
    private String orderPasscode;

    public User() {}

    public User(String username, String password, String cafeName) {
        this.username = username;
        this.password = password;
        this.cafeName = cafeName;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    
    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }

    public String getCafeName() { return cafeName; }
    public void setCafeName(String cafeName) { this.cafeName = cafeName; }

    public String getAdminPasscode() { return adminPasscode; }
    public void setAdminPasscode(String adminPasscode) { this.adminPasscode = adminPasscode; }

    public String getOrderPasscode() { return orderPasscode; }
    public void setOrderPasscode(String orderPasscode) { this.orderPasscode = orderPasscode; }
}
