package com.example.scheduler.admin.controller;

import com.example.scheduler.admin.dto.PageResult;
import com.example.scheduler.admin.entity.JobLog;
import com.example.scheduler.admin.service.JobLogService;
import com.example.scheduler.common.dto.ApiResponse;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

@RestController
@RequestMapping("/api/job-logs")
public class JobLogController {

    private final JobLogService jobLogService;

    public JobLogController(JobLogService jobLogService) {
        this.jobLogService = jobLogService;
    }

    @GetMapping
    public ApiResponse<PageResult<JobLog>> page(
            @RequestParam(required = false) Long jobId,
            @RequestParam(required = false) String appName,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endTime,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(jobLogService.page(jobId, appName, status, startTime, endTime, page, size));
    }
}
