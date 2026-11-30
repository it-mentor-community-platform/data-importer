package com.itmentorcommunityplatform.dataimporter.service;

import com.itmentorcommunityplatform.dataimporter.config.DataImporterProperties;
import com.itmentorcommunityplatform.dataimporter.dto.event.ProjectUpdatedEvent;
import com.itmentorcommunityplatform.dataimporter.google.GoogleSheetsClient;
import com.itmentorcommunityplatform.dataimporter.mapper.ProjectSheetsMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class UpdateProjectInSheetsService {

    private static final String PROJECTS_LIST_RANGE_FOR_UPDATE = "Projects!D%d:G%d";
    private static final String REVIEWS_LIST_RANGE_FOR_UPDATE = "Reviews!D%d";
    private static final String SPONSORED_REVIEWS_LIST_RANGE_FOR_UPDATE = "'Спонсируемые ревью'!B%d";

    private static final String PROJECTS_LIST_RANGE_FOR_READ = "Projects!E:E";
    private static final String REVIEWS_LIST_RANGE_FOR_READ = "Reviews!D:D";
    private static final String SPONSORED_REVIEWS_LIST_RANGE_FOR_READ = "'Спонсируемые ревью'!B:B";

    private final ProjectSheetsMapper mapper;
    private final GoogleSheetsClient googleSheetsClient;
    private final DataImporterProperties props;

    public void updateProjectImplementationInSheets(ProjectUpdatedEvent event) {
        if (areUrlsIdentical(event.previousGithubRepositoryUrl(), event.githubRepositoryUrl())) {
            log.info("Skipping project {}: repository URL has not changed", event.id());
            return;
        }

        String spreadsheetId = props.getProjectSpreadsheetId();

        Optional<Map<String, List<List<Object>>>> projectsUpdates = buildProjectUpdates(event, spreadsheetId);
        if (projectsUpdates.isEmpty()) {
            return;
        }

        Map<String, List<List<Object>>> allUpdates = buildAllUpdates(event, spreadsheetId, projectsUpdates.get());

        googleSheetsClient.updateRanges(spreadsheetId, allUpdates);
        log.info("Successfully updated {} ranges for project implementation by ID {}", allUpdates.size(), event.id());
    }

    private Map<String, List<List<Object>>> buildAllUpdates(ProjectUpdatedEvent event, String spreadsheetId,
                                                            Map<String, List<List<Object>>> projectsUpdates) {
        Map<String, List<List<Object>>> allUpdates = new HashMap<>(projectsUpdates);

        allUpdates.putAll(buildUpdatesForList(REVIEWS_LIST_RANGE_FOR_READ, REVIEWS_LIST_RANGE_FOR_UPDATE,
                event.previousGithubRepositoryUrl(), List.of(event.githubRepositoryUrl()), spreadsheetId));

        allUpdates.putAll(buildUpdatesForList(SPONSORED_REVIEWS_LIST_RANGE_FOR_READ,
                SPONSORED_REVIEWS_LIST_RANGE_FOR_UPDATE, event.previousGithubRepositoryUrl(),
                List.of(event.githubRepositoryUrl()), spreadsheetId));

        return allUpdates;
    }

    private Optional<Map<String, List<List<Object>>>> buildProjectUpdates(ProjectUpdatedEvent event, String spreadsheetId) {
        List<List<Object>> rows = readSheet(PROJECTS_LIST_RANGE_FOR_READ, spreadsheetId);

        boolean hasPreviousUrl = false;
        boolean hasActualUrl = false;

        Map<String, List<List<Object>>> updates = new HashMap<>();
        List<Object> updatedProjectRow = buildUpdatedProjectRowForProjectsSheet(event.githubRepositoryUrl());

        for (int i = 0; i < rows.size(); i++) {
            List<Object> row = rows.get(i);
            if (row.isEmpty()) continue;

            String currentUrl = String.valueOf(row.getFirst());

            if (areUrlsIdentical(event.previousGithubRepositoryUrl(), currentUrl)) {
                hasPreviousUrl = true;
                String updateRange = buildUpdateRange(PROJECTS_LIST_RANGE_FOR_UPDATE, i + 1);
                updates.put(updateRange, List.of(updatedProjectRow));
            }

            if (areUrlsIdentical(event.githubRepositoryUrl(), currentUrl)) {
                hasActualUrl = true;
            }
        }

        if (!hasPreviousUrl) {
            logProjectUpdateStatus(event.id(), hasActualUrl);
            return Optional.empty();
        }

        log.info("Found {} rows to update in Projects sheet", updates.size());
        return Optional.of(updates);
    }

    private void logProjectUpdateStatus(Long projectId, boolean hasActualUrl) {
        if (hasActualUrl) {
            log.info("Project implementation {} has already been updated in Projects sheet", projectId);
            return;
        }

        log.warn("Neither previous nor actual repository URL found in Projects sheet for project {}", projectId);
    }

    private Map<String, List<List<Object>>> buildUpdatesForList(String readRange, String updateRangeTemplate,
                                                                String previousGithubRepositoryUrl,
                                                                List<Object> updatedValues, String spreadsheetId) {
        List<List<Object>> rows = readSheet(readRange, spreadsheetId);

        Map<String, List<List<Object>>> updates = new HashMap<>();

        for (int i = 0; i < rows.size(); i++) {
            List<Object> row = rows.get(i);
            if (row.isEmpty()) {
                continue;
            }

            String currentGithubRepositoryUrl = String.valueOf(row.getFirst());
            if (!areUrlsIdentical(previousGithubRepositoryUrl, currentGithubRepositoryUrl)) {
                continue;
            }

            int rowNumber = i + 1;
            String updateRange = buildUpdateRange(updateRangeTemplate, rowNumber);

            updates.put(updateRange, List.of(updatedValues));
        }
        log.info("Find {} values for updating {} range", updates.size(), readRange);
        return updates;
    }

    private List<List<Object>> readSheet(String range, String spreadsheetId) {
        try {
            return googleSheetsClient.readSheet(spreadsheetId, range);
        } catch (IOException e) {
            log.error("Failed to read range {} in spreadsheet {}", range, spreadsheetId, e);
            throw new RuntimeException("Failed to read spreadsheet values", e);
        }
    }

    private List<Object> buildUpdatedProjectRowForProjectsSheet(String actualGithubRepositoryUrl) {
        return List.of(mapper.extractRepositoryName(actualGithubRepositoryUrl),
                actualGithubRepositoryUrl,
                mapper.extractGithubUsername(actualGithubRepositoryUrl),
                mapper.extractGithubUserUrl(actualGithubRepositoryUrl));
    }

    private String buildUpdateRange(String template, int rowNumber) {
        return template.contains(":")
                ? template.formatted(rowNumber, rowNumber)
                : template.formatted(rowNumber);
    }

    private boolean areUrlsIdentical(String previousGithubRepositoryUrl, String currentGithubRepositoryUrl) {
        if (previousGithubRepositoryUrl == null || currentGithubRepositoryUrl == null) {
            return false;
        }

        String normalizedPreviousUrl = previousGithubRepositoryUrl.toLowerCase().strip().replaceAll("/+$", "");
        String normalizedActualUrl = currentGithubRepositoryUrl.toLowerCase().strip().replaceAll("/+$", "");
        return normalizedActualUrl.equals(normalizedPreviousUrl);
    }
}