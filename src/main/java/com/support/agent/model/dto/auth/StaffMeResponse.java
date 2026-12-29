package com.support.agent.model.dto.auth;

import java.util.List;

public record StaffMeResponse(String username, String displayName, List<String> roles) {
}
