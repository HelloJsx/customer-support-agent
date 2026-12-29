package com.support.agent.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Local staff account used by the support workbench. Roles are always taken from this record
 * when issuing staff tokens.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "staff_accounts")
public class StaffAccount extends BaseEntity {

    @Column(name = "username", nullable = false, unique = true, length = 64)
    private String username;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @Column(name = "display_name", nullable = false, length = 128)
    private String displayName;

    @Column(name = "role", nullable = false, length = 32)
    private String role;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;
}
