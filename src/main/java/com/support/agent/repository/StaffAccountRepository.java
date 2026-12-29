package com.support.agent.repository;

import com.support.agent.model.entity.StaffAccount;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface StaffAccountRepository extends JpaRepository<StaffAccount, UUID> {

    Optional<StaffAccount> findByUsername(String username);

    Optional<StaffAccount> findByUsernameAndEnabledTrue(String username);
}
