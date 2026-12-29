package io.github.codexdroid;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Network-constrained release metadata check. The installer only runs from the UI. */
public final class UpdateJob extends JobService {
  private JobParameters current;

  @Override
  public boolean onStartJob(JobParameters params) {
    current = params;
    DroidApp app = (DroidApp) getApplication();
    app.ui.post(
        () -> {
          if (current != params) return;
          app.releases.check(
              false,
              ignored -> {
                if (current != params) return;
                current = null;
                jobFinished(params, false);
              });
        });
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters params) {
    current = null;
    return false;
  }
}
