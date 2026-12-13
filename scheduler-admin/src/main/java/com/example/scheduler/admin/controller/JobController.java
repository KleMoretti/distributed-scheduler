package com.example.scheduler.admin.controller;

import com.example.scheduler.admin.dto.UpdateJobBasicRequest;
import com.example.scheduler.admin.entity.JobInfo;
import com.example.scheduler.admin.service.JobManageService;
import com.example.scheduler.common.dto.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/jobs")
public class JobController {

    private final JobManageService jobManageService;

    public JobController(JobManageService jobManageService) {
        this.jobManageService = jobManageService;
    }

    @PostMapping
    public ApiResponse<Long> create(@Valid @RequestBody JobInfo jobInfo) {
        return ApiResponse.ok(jobManageService.create(jobInfo));
    }

    @GetMapping
    public ApiResponse<List<JobInfo>> list(@RequestParam(required = false) String appName) {
        return ApiResponse.ok(jobManageService.list(appName));
    }

    @PutMapping("/{id}/status")
    public ApiResponse<Integer> changeStatus(@PathVariable Long id, @RequestParam int status) {
        return ApiResponse.ok(jobManageService.updateStatus(id, status));
    }

    @PutMapping("/{id}/cron")
    public ApiResponse<Integer> changeCron(@PathVariable Long id, @RequestParam String cron) {
        return ApiResponse.ok(jobManageService.updateCron(id, cron));
    }

    @PutMapping("/{id}/basic")
    public ApiResponse<Integer> updateBasic(@PathVariable Long id, @Valid @RequestBody UpdateJobBasicRequest request) {
        return ApiResponse.ok(jobManageService.updateBasicInfo(id, request));
    }

    @PostMapping("/{id}/trigger")
    public ApiResponse<Integer> triggerNow(@PathVariable Long id) {
        return ApiResponse.ok(jobManageService.triggerNow(id));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Integer> delete(@PathVariable Long id) {
        return ApiResponse.ok(jobManageService.delete(id));
    }
}
