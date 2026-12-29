package com.support.agent.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Maps an external SSO subject to a local customer number when the IdP does not emit
 * {@code customer_no} directly.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "customer_identity_bindings")
public class CustomerIdentityBinding extends BaseEntity {

    @Column(name = "provider", nullable = false, length = 64)
    private String provider;

    @Column(name = "subject", nullable = false, length = 255)
    private String subject;

    @Column(name = "customer_no", nullable = false, length = 64)
    private String customerNo;
}
