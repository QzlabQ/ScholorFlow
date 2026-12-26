package org.scholarflow.auth.api;

/** 注册时可选的自述资料，不参与身份核实或门户授权。 */
public record ResearcherProfile(String displayName, String email, String institutionName) {
    @Override
    public String toString() {
        return "ResearcherProfile[redacted]";
    }
}
