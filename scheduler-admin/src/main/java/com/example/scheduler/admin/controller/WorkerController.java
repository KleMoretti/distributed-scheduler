package com.example.scheduler.admin.controller;

import com.example.scheduler.admin.service.WorkerMonitorService;
import com.example.scheduler.common.dto.ApiResponse;
import com.example.scheduler.common.dto.WorkerNodeInfo;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/workers")
public class WorkerController {

    private final WorkerMonitorService workerMonitorService;

    public WorkerController(WorkerMonitorService workerMonitorService) {
        this.workerMonitorService = workerMonitorService;
    }

    @GetMapping
    public ApiResponse<List<WorkerNodeInfo>> listAlive(@RequestParam(required = false) String appName) {
        return ApiResponse.ok(workerMonitorService.listAliveWorkers(appName));
    }
}
