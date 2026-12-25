package com.itmentorcommunityplatform.dataimporter.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;

public record QuestionUpsertRequestDto(

        String specialization,

        String category,

        @JsonProperty("category_interview_prep_website_url")
        String categoryInterviewPrepWebsiteUrl,

        String title,

        String answer,

        @JsonProperty("question_interview_prep_website_url")
        String questionInterviewPrepWebsiteUrl

) {
}
