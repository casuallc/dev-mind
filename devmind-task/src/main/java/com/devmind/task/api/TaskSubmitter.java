package com.devmind.task.api;

/**
 * CAP-80/CAP-119 跨模块任务提交门面：业务模块只依赖 api 包即可提交一次性任务，
 * 由 {@code devmind-task} 的 AsyncTaskService 实现；调用方以 ObjectProvider 探测装配。
 */
public interface TaskSubmitter {

    /** 一次性任务提交（IMMEDIATE/DELAY，固定 max_runs=1）。返回任务 id。 */
    String submit(String type, String payload, TaskOptions opts);
}
