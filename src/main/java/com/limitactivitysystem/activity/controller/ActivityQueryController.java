package com.limitactivitysystem.activity.controller;

import com.limitactivitysystem.activity.dto.ActivityResponse;
import com.limitactivitysystem.activity.service.ActivityQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.web.bind.annotation.RequestParam;
import java.util.List;

@RestController
@RequestMapping("/activities")
public class ActivityQueryController {

    private final ActivityQueryService activityQueryService;

    public ActivityQueryController(ActivityQueryService activityQueryService) {
        this.activityQueryService = activityQueryService;
    }

    @GetMapping
    public List<ActivityResponse> listActivities(
            @RequestParam(name = "beforeId", required = false) @jakarta.validation.constraints.Positive Long before,
            @RequestParam(name = "limit", required = false) @jakarta.validation.constraints.Min(1)
            @jakarta.validation.constraints.Max(100) Integer limit) {
        return before == null && limit == null ? activityQueryService.listPublished()
                : activityQueryService.listPublished(before, limit == null ? 50 : limit);
    }

    @GetMapping("/{id}")
    public ActivityResponse getActivity(@PathVariable("id") Long id) {
        return activityQueryService.getPublished(id);
    }
}
