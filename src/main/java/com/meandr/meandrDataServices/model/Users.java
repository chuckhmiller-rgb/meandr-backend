package com.meandr.meandrDataServices.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

@Entity
@Table(
        name = "application_users",
        schema = "meandr",
        uniqueConstraints = {
            @UniqueConstraint(name = "email_unique", columnNames = "email"),
            @UniqueConstraint(name = "application_users_idx", columnNames = {"email", "username"})
        }
)

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ToString(exclude = {"passwordHash", "bio"}) // exclude sensitive/large fields
public class Users {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "user_id")
    private Long id;

    @Builder.Default
    @Column(name = "tier", nullable = false, length = 20)
    private String tier = "registered";

    @Column(name = "navigation_app", length = 20)
    private String navigationApp;

    @Column(name = "navigation_voice", length = 100)
    private String navigationVoice;

    /** EV profile: how far the car goes on a full charge, and which plug it uses (NACS, CCS, CHADEMO, J1772). */
    @Column(name = "vehicle_range_miles")
    private Integer vehicleRangeMiles;

    @Column(name = "charger_type", length = 20)
    private String chargerType;

    /** Comma-separated plug types the driver has adapters for, e.g. "CCS,J1772". */
    @Column(name = "adapter_types", length = 60)
    private String adapterTypes;

    /** Share of the car's range to keep in reserve when planning charging stops (null means 15). */
    @Column(name = "range_buffer_percent")
    private Integer rangeBufferPercent;

    @Column(name = "username", length = 50, nullable = false, unique = true)
    private String username;

    @Column(name = "email", length = 255, nullable = false, unique = true)
    private String email;

    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    @Column(name = "password_hash", length = 255, nullable = false)
    private String passwordHash;

    @Column(name = "first_name", length = 100)
    private String firstName;

    @Column(name = "last_name", length = 100)
    private String lastName;

    @Column(name = "display_name", length = 100)
    private String displayName;

    @Column(name = "phone", length = 30)
    private String phone;

    @Column(name = "country_code", length = 20)
    private String countryCode;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private UserStatus status = UserStatus.ACTIVE;

    @Builder.Default
    @Column(name = "email_verified", nullable = false)
    private boolean emailVerified = false;

    @Column(name = "email_verified_at")
    private LocalDateTime emailVerifiedAt;

    @Builder.Default
    @Column(name = "phone_verified", nullable = false)
    private boolean phoneVerified = false;

    @Column(name = "avatar_url", length = 512)
    private String avatarUrl;

    @Lob
    @Column(name = "bio")
    private String bio;

    @Column(name = "settings", length = 4000)
    private String settings;

    @Column(name = "last_login_at")
    private LocalDateTime lastLoginAt;

    @Column(name = "last_login_ip", length = 45)
    private String lastLoginIp;

    @Column(name = "last_password_changed_at")
    private LocalDateTime lastPasswordChangedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;
    
    @Column(name = "premium_until")
    private LocalDateTime premiumUntil;          // UTC; premium while this is in the future

    @Column(name = "stripe_customer_id", length = 64)
    private String stripeCustomerId;

    @Column(name = "stripe_subscription_id", length = 64)
    private String stripeSubscriptionId;

    // Lifecycle callbacks (alternative to database defaults)
    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    
}
