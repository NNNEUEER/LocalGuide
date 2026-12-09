package com.travelmind.agent.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class SessionMetaData {

    private String city;

    private String language;

    private String location;

    private String zoneId;
}
