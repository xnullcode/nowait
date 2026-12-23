package com.xnullcode.authservice.dto;

public class UnlockRequest {
    private String panel;
    private String passcode;

    public UnlockRequest() {}

    public UnlockRequest(String panel, String passcode) {
        this.panel = panel;
        this.passcode = passcode;
    }

    public String getPanel() { return panel; }
    public void setPanel(String panel) { this.panel = panel; }

    public String getPasscode() { return passcode; }
    public void setPasscode(String passcode) { this.passcode = passcode; }
}
