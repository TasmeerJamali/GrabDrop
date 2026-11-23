package com.google.mediapipe.tasks.core.logging;

import android.content.Context;

/**
 * GrabDrop replacement for MediaPipe's usage-statistics logger factory.
 *
 * <p>The stock factory in com.google.mediapipe:tasks-core:1.2.0 always builds a logger that reports
 * task usage to Google through DataTransport, with no supported switch to turn it off. GrabDrop's
 * build removes that factory and the two classes behind it from the official library (see
 * tools/mediapipe/repack_tasks_core.py) and provides this class with the same public signature,
 * returning MediaPipe's own no-op logger. Hand tracking runs entirely on the phone.
 *
 * <p>MediaPipe is Apache-2.0; this file is a modification of it.
 */
public final class TasksStatsLoggerFactory {
    public TasksStatsLoggerFactory() {}

    public static TasksStatsLogger create(Context context, String taskName, String runningMode) {
        return TasksStatsDummyLogger.create(context, taskName, runningMode);
    }
}
