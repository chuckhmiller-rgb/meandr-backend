package com.meandr.meandrDataServices.dto;

import com.meandr.meandrDataServices.model.Users;
import com.meandr.meandrDataServices.security.TierPolicy;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class UserSelfDto {

    private final Long id;
    private final String username;
    private final String email;
    private final boolean emailVerified;
    private final String firstName;
    private final String lastName;
    private final String displayName;
    private final String phone;
    private final String countryCode;
    private final String avatarUrl;
    private final String bio;
    private final String navigationApp;
    private final String navigationVoice;
    private final Integer vehicleRangeMiles;
    private final String chargerType;
    private final String adapterTypes;
    private final Integer rangeBufferPercent;
    private final String tier;
    private final String premiumUntil;        // ISO-8601 in UTC (ends with Z), or null
    private final boolean canManageBilling;   // true once the user has paid through Stripe
    private final LocalDateTime createdAt;

    public static UserSelfDto from(Users u) {
        return UserSelfDto.builder()
                .id(u.getId())
                .username(u.getUsername())
                .email(u.getEmail())
                .emailVerified(u.isEmailVerified())
                .firstName(u.getFirstName())
                .lastName(u.getLastName())
                .displayName(u.getDisplayName())
                .phone(u.getPhone())
                .countryCode(u.getCountryCode())
                .avatarUrl(u.getAvatarUrl())
                .bio(u.getBio())
                .navigationApp(u.getNavigationApp())
                .navigationVoice(u.getNavigationVoice())
                .vehicleRangeMiles(u.getVehicleRangeMiles())
                .chargerType(u.getChargerType())
                .adapterTypes(u.getAdapterTypes())
                .rangeBufferPercent(u.getRangeBufferPercent())
                .tier(com.meandr.meandrDataServices.security.TierPolicy.effectiveTier(u))
                .premiumUntil(u.getPremiumUntil() == null ? null
                        : u.getPremiumUntil().toInstant(ZoneOffset.UTC).toString())
                .canManageBilling(u.getStripeCustomerId() != null && !u.getStripeCustomerId().isBlank())
                .createdAt(u.getCreatedAt())
                .build();
    }
}