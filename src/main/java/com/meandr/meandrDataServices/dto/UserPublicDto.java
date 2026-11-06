package com.meandr.meandrDataServices.dto;

import com.meandr.meandrDataServices.model.Users;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class UserPublicDto {

    private final String username;
    private final String displayName;
    private final String avatarUrl;

    public static UserPublicDto from(Users u) {
        return UserPublicDto.builder()
                .username(u.getUsername())
                .displayName(u.getDisplayName())
                .avatarUrl(u.getAvatarUrl())
                .build();
    }
}