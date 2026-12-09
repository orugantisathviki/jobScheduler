package com.scheduler.core.execution;

/**
 * Executable unit of work associated with a {@code jobType}.
 */
@FunctionalInterface
public interface JobHandler {

    /**
     * Executes the job logic for the given attempt context.
     *
     * @throws Exception if execution fails or is interrupted.
     */
    void execute(JobExecutionContext context) throws Exception;
}
