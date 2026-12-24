package com.itmentorcommunityplatform.dataimporter.service;

import com.itmentorcommunityplatform.dataimporter.config.DataImporterProperties;
import com.itmentorcommunityplatform.dataimporter.dto.request.QuestionUpsertRequestDto;
import com.itmentorcommunityplatform.dataimporter.google.GoogleSheetsClient;
import com.itmentorcommunityplatform.dataimporter.httpclient.IntervalRepetitionServiceHttpClient;
import com.itmentorcommunityplatform.dataimporter.model.ImportExecution;
import com.itmentorcommunityplatform.dataimporter.model.ImportType;
import com.itmentorcommunityplatform.dataimporter.model.SourceReadStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
@Slf4j
@RequiredArgsConstructor
public class QuestionImportService implements ImportCommand {

    private static final String ANSWERS_SHEET_PREFIX = "Ответы - ";
    private static final String SUMMARY_SHEET_NAME = "Сводный лист";

    private static final int SUMMARY_URL_COLUMN = 0;
    private static final int SUMMARY_TITLE_COLUMN = 2;

    private final GoogleSheetsClient googleSheetsClient;
    private final DataImporterProperties properties;
    private final IntervalRepetitionServiceHttpClient httpClient;

    private final Counter questionsImportSuccessCounter;
    private final Counter questionsImportErrorCounter;
    private final Timer questionsImportDurationTimer;
    private final ImportExecutionService executionService;

    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "question-import-thread"));

    @Override
    public ImportType getImportType() {
        return ImportType.QUESTIONS;
    }

    @Override
    public void startImportAsync(ImportExecution execution) {
        executor.submit(() -> {
            try {
                doImportMeasured(execution);
            } catch (Exception e) {
                log.error("Unexpected error in question import, executionId={}", execution.getId(), e);
            }
        });
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    private void doImportMeasured(ImportExecution execution) {
        questionsImportDurationTimer.record(() -> doImport(execution));
    }

    private void doImport(ImportExecution execution) {
        log.info("Starting question import (async)...");

        boolean sourceReadFailed = false;

        try {
            for (DataImporterProperties.InterviewQuestionSource source : properties.getInterviewQuestionSources()) {
                try {
                    if (!importSource(execution, source)) {
                        sourceReadFailed = true;
                    }
                } catch (Exception e) {
                    sourceReadFailed = true;
                    log.error("Failed to import questions for specialization={}", source.getSpecialization(), e);
                }
            }
        } catch (Exception e) {
            log.error("Question import aborted, executionId={}", execution.getId(), e);
            executionService.finishFailed(execution, execution.getSuccessCount(), execution.getErrorCount(),
                    sourceReadFailed ? SourceReadStatus.FAILED : SourceReadStatus.SUCCESS);
            return;
        }

        if (sourceReadFailed) {
            executionService.finishFailed(execution, execution.getSuccessCount(), execution.getErrorCount(),
                    SourceReadStatus.FAILED);
        } else {
            executionService.finishSuccessfully(execution, execution.getSuccessCount(), execution.getErrorCount());
        }

        log.info("Question import finished. Success: {}, failed: {}",
                execution.getSuccessCount(), execution.getErrorCount());
    }

    private boolean importSource(ImportExecution execution, DataImporterProperties.InterviewQuestionSource source)
            throws IOException {
        log.info("Importing source={}...", source.getSpecialization());

        String specialization = source.getSpecialization();
        String spreadsheetId = source.getSpreadsheetId();
        Boolean hasHeaderRow = source.isHasHeaderRow();

        boolean allSheetsRead = true;

        Map<String, String> categoryUrls = Map.of();
        try {
            categoryUrls = loadCategoryUrls(spreadsheetId);
            log.info("Loaded {} category links, specialization={}", categoryUrls.size(), specialization);
        } catch (Exception e) {
            allSheetsRead = false;
            log.error("Failed to read summary sheet={}, specialization={}. Questions will be imported without links",
                    SUMMARY_SHEET_NAME, specialization, e);
        }

        List<String> sheetNames = googleSheetsClient.getSheetNames(spreadsheetId);

        List<String> questionSheets = sheetNames.stream()
                .filter(name -> name.startsWith(ANSWERS_SHEET_PREFIX))
                .toList();

        for (String sheetName : questionSheets) {
            try {
                importSheet(execution, spreadsheetId, specialization, sheetName, categoryUrls, hasHeaderRow);
            } catch (Exception e) {
                allSheetsRead = false;
                log.error("Failed to import sheet={}, specialization={}", sheetName, specialization, e);
            }
        }

        log.info("Importing source={} completed.", source.getSpecialization());

        return allSheetsRead;
    }

    private Map<String, String> loadCategoryUrls(String spreadsheetId) throws IOException {
        List<List<Object>> rows = googleSheetsClient.readSheet(spreadsheetId, SUMMARY_SHEET_NAME);

        Map<String, String> categoryUrls = new HashMap<>();
        for (List<Object> row : rows) {
            String url = cell(row, SUMMARY_URL_COLUMN);
            String category = cell(row, SUMMARY_TITLE_COLUMN);

            if (url.startsWith("http") && !category.isBlank()) {
                categoryUrls.put(normalize(category), url.endsWith("/") ? url : url + "/");
            }
        }
        return categoryUrls;
    }

    private void importSheet(ImportExecution execution,
                             String spreadsheetId,
                             String specialization,
                             String sheetName,
                             Map<String, String> categoryUrls,
                             Boolean hasHeaderRow) throws IOException {
        String category = sheetName.substring(ANSWERS_SHEET_PREFIX.length());
        String categoryUrl = categoryUrls.get(normalize(category));

        log.info("Importing questions: specialization={}, category={}", specialization, category);

        if (categoryUrl == null) {
            log.warn("No guide link for category: specialization={}, category={}", specialization, category);
        }

        List<List<Object>> rows = googleSheetsClient
                .readSheet(spreadsheetId, sheetName);

        if (rows.isEmpty()) {
            log.info("Sheet returned empty result.");
            return;
        }

        int firstDataRow = hasHeaderRow ? 1 : 0;
        int questionNumber = 0;

        for (int i = firstDataRow; i < rows.size(); i++) {
            List<Object> row = rows.get(i);

            String title = cell(row, 0);
            if (title.isBlank()) {
                log.warn("Skipping row without title: sheet={}, row={}", sheetName, i + 1);
                continue;
            }

            questionNumber++;

            String answer = cell(row, 1);
            if (answer.isBlank()) {
                log.warn("Skipping question without answer: sheet={}, row={}", sheetName, i + 1);
                continue;
            }

            String questionUrl = categoryUrl == null
                    ? null
                    : categoryUrl + "#" + buildAnchor(questionNumber, title);

            QuestionUpsertRequestDto requestDto = new QuestionUpsertRequestDto(
                    specialization,
                    category,
                    categoryUrl,
                    title,
                    answer,
                    questionUrl);

            try {
                httpClient.upsertQuestion(requestDto);
                questionsImportSuccessCounter.increment();
                execution.recordSuccess();
                log.info("Imported question: Specialization = {}, Category = {}, Title = {}",
                        requestDto.specialization(),
                        requestDto.category(),
                        requestDto.title());
            } catch (Exception ex) {
                questionsImportErrorCounter.increment();
                execution.recordFailure();
                log.error("Failed to import question at row {}.Specialization = {}, Category = {}, Title = {}",
                        i,
                        requestDto.specialization(),
                        requestDto.category(),
                        requestDto.title(),
                        ex);
            }

        }

        log.info("Questions with specialization = {} and category = {} import finished.",
                specialization,
                category);
    }

    private static String buildAnchor(int number, String title) {
        String slug = title.strip()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{M}\\p{N}\\s_-]", "")
                .replaceAll("\\s", "-");
        return number + "-" + slug;
    }

    private static String normalize(String value) {
        return value.replace('\u00A0', ' ')
                .strip()
                .replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT)
                .replace('ё', 'е');
    }

    private static String cell(List<Object> row, int index) {
        if (row == null || row.size() <= index || row.get(index) == null) {
            return "";
        }
        return String.valueOf(row.get(index)).trim();
    }
}