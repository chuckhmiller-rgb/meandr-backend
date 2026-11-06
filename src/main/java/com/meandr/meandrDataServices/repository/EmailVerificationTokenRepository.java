package com.meandr.meandrDataServices.repository;

import com.meandr.meandrDataServices.model.EmailVerificationToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

public interface EmailVerificationTokenRepository extends JpaRepository<EmailVerificationToken, Long> {
    Optional<EmailVerificationToken> findByTokenHash(String tokenHash);
    Optional<EmailVerificationToken> findTopByUserIdOrderByCreatedAtDesc(Long userId);

    @Modifying
    @Query("update EmailVerificationToken t set t.usedAt = CURRENT_TIMESTAMP where t.userId = :userId and t.usedAt is null")
    void invalidateAllForUser(@Param("userId") Long userId);
}
