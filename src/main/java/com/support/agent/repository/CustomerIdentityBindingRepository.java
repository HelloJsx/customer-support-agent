package com.support.agent.repository;

import com.support.agent.model.entity.CustomerIdentityBinding;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CustomerIdentityBindingRepository extends JpaRepository<CustomerIdentityBinding, UUID> {

    Optional<CustomerIdentityBinding> findByProviderAndSubject(String provider, String subject);
}
