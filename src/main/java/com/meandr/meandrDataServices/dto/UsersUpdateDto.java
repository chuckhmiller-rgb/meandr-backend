
package com.meandr.meandrDataServices.dto;

import lombok.Data;

/**
 *
 * @author chuck
 */
@Data

public class UsersUpdateDto {

    private String firstName;
    private String lastName;
    private String displayName;
    private String phone;
    private String countryCode;
    private String bio;
    private String avatarUrl;
    private String navigationVoice;
    private String navigationApp;

}
