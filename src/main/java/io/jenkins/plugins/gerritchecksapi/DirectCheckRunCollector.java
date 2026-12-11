// Copyright (C) 2022 The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package io.jenkins.plugins.gerritchecksapi;

import com.google.gerrit.extensions.restapi.Url;
import com.google.inject.Inject;
import com.google.inject.Provider;
import com.google.inject.Singleton;

import hudson.model.Cause;
import hudson.model.Job;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.Run;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.gerritchecksapi.rest.Action;
import io.jenkins.plugins.gerritchecksapi.rest.CheckRun;
import io.jenkins.plugins.gerritchecksapi.rest.AbstractCheckRunFactory;
import io.jenkins.plugins.gerritchecksapi.rest.GerritMultiBranchCheckRunFactory;
import io.jenkins.plugins.gerritchecksapi.rest.GerritTriggerCheckRunFactory;
import io.jenkins.plugins.gerritchecksapi.rest.GerritTriggerRerunAction;
import io.jenkins.plugins.gerritchecksapi.rest.RerunAction;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;

import org.apache.log4j.Logger;
import org.jenkinsci.plugins.lucene.search.FreeTextSearchItemImplementation;
import org.jenkinsci.plugins.lucene.search.databackend.SearchBackendManager;

@Singleton
public class DirectCheckRunCollector implements CheckRunCollector {
    private static final Logger LOG = Logger.getLogger(DirectCheckRunCollector.class);
    private static final int MAX_DOWNSTREAM_DEPTH = 10;
    private static final int MAX_RECENT_BUILDS_PER_JOB = 100;
    private static final String GERRIT_EVENT_TYPE = "GERRIT_EVENT_TYPE";
    private static final String CHANGE_MERGED_EVENT = "change-merged";

  private final Jenkins jenkins;
  private final Provider<SearchBackendManager> managerProvider;
  private final GerritTriggerCheckRunFactory gerritTriggerCheckRunFactory;
  private final GerritMultiBranchCheckRunFactory gerritMultiBranchCheckRunFactory;

  @Inject
  DirectCheckRunCollector(
      Jenkins jenkins,
      Provider<SearchBackendManager> managerProvider,
      GerritTriggerCheckRunFactory gerritTriggerCheckRunFactory,
      GerritMultiBranchCheckRunFactory gerritMultiBranchCheckRunFactory) {
    this.jenkins = jenkins;
    this.managerProvider = managerProvider;
    this.gerritTriggerCheckRunFactory = gerritTriggerCheckRunFactory;
    this.gerritMultiBranchCheckRunFactory = gerritMultiBranchCheckRunFactory;
  }

  @Override
  public Map<Job<?, ?>, List<CheckRun>> collectFor(PatchSetId ps) {
    Map<Job<?, ?>, List<CheckRun>> checkRuns = new HashMap<>();
    List<Map.Entry<Job<?, ?>, CheckRun>> stageCheckRuns = new ArrayList<>();
    if (jenkins.getPlugin("gerrit-trigger") != null) {
      checkRuns.putAll(collectGerritTriggerRuns(ps, stageCheckRuns));
    }
    if (jenkins.getPlugin("gerrit-code-review") != null) {
      checkRuns.putAll(collectGerritMultiBranchRuns(ps, stageCheckRuns));
    }
    collectDownstreamCheckRuns(ps, checkRuns, stageCheckRuns);
    // The stages are not runs of their own, so they are added only now, when the
    // downstream traversal above is done and cannot pick them up.
    for (Map.Entry<Job<?, ?>, CheckRun> stageCheckRun : stageCheckRuns) {
      checkRuns
          .computeIfAbsent(stageCheckRun.getKey(), job -> new ArrayList<>())
          .add(stageCheckRun.getValue());
    }
    return checkRuns;
  }

  @SuppressWarnings("rawtypes")
  private Map<Job<?, ?>, List<CheckRun>> collectGerritTriggerRuns(
      PatchSetId ps, List<Map.Entry<Job<?, ?>, CheckRun>> stageCheckRuns) {
    SearchBackendManager manager = getSearchBackendManager();
    try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
      Map<Job<?, ?>, List<Run>> hits =
          queryRuns(String.format("p:\"refs/changes/%s\"", ps.toRef()), manager).stream()
              .filter(DirectCheckRunCollector::isTriggeredByGerritEvent)
              .filter(run -> !isChangeMergedEvent(run))
              .sorted(Comparator.comparing(Run::getNumber))
              .collect(Collectors.groupingBy(Run::getParent));

      Map<Job<?, ?>, List<CheckRun>> checkRuns = new HashMap<>();
      for (Map.Entry<Job<?, ?>, List<Run>> entry : hits.entrySet()) {
        List<Run> runs = entry.getValue();
        List<CheckRun> checks = new ArrayList<>();
        for (int i = 0; i < runs.size(); i++) {
          Run run = runs.get(i);
          CheckRun checkRun = gerritTriggerCheckRunFactory.create(ps, run.getParent(), run, i + 1);
          checks.add(checkRun);
          // The runs are ordered by their build number, the last one is the newest.
          if (i == runs.size() - 1) {
            addStageCheckRuns(ps, run, checkRun, entry.getKey(), stageCheckRuns);
          }
        }
        checkRuns.put(entry.getKey(), checks);
      }
      return checkRuns;
    }
  }

  /**
   * Checks that a run was really triggered by a Gerrit event.
   *
   * <p>The Lucene query for the change ref also matches runs that only store the ref in a build
   * parameter of their own, e.g. pipelines started with parameters manually or by another job.
   * Builds triggered by gerrit-trigger always carry a non-empty GERRIT_EVENT_TYPE parameter,
   * which distinguishes real trigger events from such look-alikes.
   */
  private static boolean isTriggeredByGerritEvent(Run<?, ?> run) {
    String eventType = gerritEventType(run);
    if (eventType == null || eventType.isEmpty()) {
      LOG.debug(String.format(
          "Ignoring run %s: no non-empty %s parameter found",
          run.getExternalizableId(), GERRIT_EVENT_TYPE));
      return false;
    }
    return true;
  }

  /**
   * Checks that the run was triggered by the change-merged event.
   *
   * <p>Such a run is not a verification of the patchset: it runs once the change has been
   * merged, carries the change ref as well, and would otherwise be reported as a check of the
   * patchset. The event is read from the parameter rather than excluded with a Lucene query,
   * because the query matches the parameter text as a whole: a run whose subject mentions the
   * same words, e.g. "Avoid to fail if the change was merged", would be excluded as well.
   */
  private static boolean isChangeMergedEvent(Run<?, ?> run) {
    return CHANGE_MERGED_EVENT.equals(gerritEventType(run));
  }

  /** The event type gerrit-trigger passed to the run, or null when there is none. */
  private static String gerritEventType(Run<?, ?> run) {
    ParametersAction parameters = run.getAction(ParametersAction.class);
    ParameterValue eventType =
        parameters == null ? null : parameters.getParameter(GERRIT_EVENT_TYPE);
    Object value = eventType == null ? null : eventType.getValue();
    return value == null ? null : value.toString().trim();
  }

  @SuppressWarnings("rawtypes")
  private Map<Job<?, ?>, List<CheckRun>> collectGerritMultiBranchRuns(
      PatchSetId ps, List<Map.Entry<Job<?, ?>, CheckRun>> stageCheckRuns) {
    SearchBackendManager manager = getSearchBackendManager();
    try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
      Map<Job<?, ?>, List<Run>> runs =
          queryRuns(String.format("j:\"%s\"", convertToUrlEncodedRef(ps)), manager).stream()
              .collect(Collectors.groupingBy(Run::getParent));

      Map<Job<?, ?>, List<CheckRun>> checkRuns = new HashMap<>();
      for (Map.Entry<Job<?, ?>, List<Run>> entry : runs.entrySet()) {
        List<CheckRun> checks = new ArrayList<>();
        int newestBuild = newestBuildOf(entry.getValue());
        for (Run run : entry.getValue()) {
          CheckRun checkRun =
              gerritMultiBranchCheckRunFactory.create(ps, run.getParent(), run, run.getNumber());
          checks.add(checkRun);
          if (run.getNumber() == newestBuild) {
            addStageCheckRuns(ps, run, checkRun, entry.getKey(), stageCheckRuns);
          }
        }
        checkRuns.put(entry.getKey(), checks);
      }
      return checkRuns;
    }
  }

  /**
   * Collects the check runs of the stages of a Pipeline build, for the builds whose stages are
   * reported as check runs of their own. They are kept aside until the whole run has been
   * collected, see {@link #collectFor}.
   *
   * <p>Only the newest build of a job is asked for them. Gerrit shows the run of a check whose
   * attempt is the highest, so a stage of a build that a rerun replaced would be the one reported
   * as the current stage of that name — and it stays there, the stage not being part of the build
   * that replaced it, which is the case a pipeline reports by renaming the stage or by leaving it
   * out.
   */
  private void addStageCheckRuns(
      PatchSetId ps,
      Run<?, ?> run,
      CheckRun parent,
      Job<?, ?> job,
      List<Map.Entry<Job<?, ?>, CheckRun>> stageCheckRuns) {
    List<CheckRun> stages =
        AbstractCheckRunFactory.computeStageCheckRuns(jenkins, ps, run, parent, absoluteRunUrl(run));
    for (CheckRun stage : stages) {
      stageCheckRuns.add(Map.entry(job, stage));
    }
  }

  /** The number of the build of a job that was run last. */
  @SuppressWarnings("rawtypes")
  private static int newestBuildOf(List<Run> runs) {
    return runs.stream().mapToInt(Run::getNumber).max().orElse(0);
  }
  private String absoluteRunUrl(Run<?, ?> run) {
    return String.format("%s%s", jenkins.getRootUrl(), run.getUrl());
  }

  @SuppressWarnings("rawtypes")
  private List<Run> queryRuns(String query, SearchBackendManager manager) {
      List<Run> foundRuns = new ArrayList<>();
      for (FreeTextSearchItemImplementation hit : manager.getHits(query, false)) {
        Job job = jenkins
                .getItemByFullName(hit.getProjectName(), Job.class);
        if (job == null) {
          // The index outlives the jobs it describes: a job that was renamed or deleted
          // since it was indexed still has its hits. Skipping the hit keeps the other
          // runs of the patchset, where failing the request would leave the change without
          // a single check.
          LOG.warn("Skipping an index hit of project " + hit.getProjectName()
              + ": the job does not exist any more");
          continue;
        }
        // Lucene returns Run.getUrl(); the display name is not a build identifier.
        final List<String> urlSegments = Arrays.asList(hit.getSearchUrl().split("/"));
        var buildNumber = urlSegments.get(urlSegments.size() - 1);
        Run run;
        try {
          run = job.getBuild(buildNumber);
        } catch (RuntimeException e) {
          // The builds of a job are loaded as they are asked for, and one that cannot be
          // loaded, e.g. because its build.xml is corrupt, throws instead of being returned.
          LOG.warn(String.format(
              "Skipping build %s of job %s: it cannot be loaded", buildNumber, job.getFullName()), e);
          continue;
        }
        if (run == null) {
          LOG.warn(String.format(
              "Skipping an index hit of build %s of job %s: the build does not exist any more",
              hit.getSearchName(), job.getFullName()));
          continue;
        }

        LOG.debug(String.format("Found job %s build %s with parent %s", job.getFullName(), run.getNumber(), run.getParent()));
        foundRuns.add(run);
      }
      return foundRuns;
  }

  private SearchBackendManager getSearchBackendManager() {
    SearchBackendManager manager = managerProvider.get();
    if (manager == null) {
      throw new MissingDependencyException(SearchBackendManager.class.getName());
    }
    return manager;
  }

  private static String convertToUrlEncodedRef(PatchSetId ps) {
    return Url.encode(ps.toRef());
  }

  @SuppressWarnings("rawtypes")
  private void collectDownstreamCheckRuns(
      PatchSetId ps,
      Map<Job<?, ?>, List<CheckRun>> checkRuns,
      List<Map.Entry<Job<?, ?>, CheckRun>> stageCheckRuns) {
    Set<String> directRunIds = new HashSet<>();
    Map<String, CheckRun> directRunByExtId = new HashMap<>();
    for (List<CheckRun> runs : checkRuns.values()) {
      for (CheckRun cr : runs) {
        directRunIds.add(cr.getExternalId());
        directRunByExtId.put(cr.getExternalId(), cr);
      }
    }
    if (directRunIds.isEmpty()) {
      return;
    }

    Map<String, List<Run<?, ?>>> downstreamMap = buildDownstreamMap();
    Set<String> traversed = new HashSet<>(directRunIds);
    for (String rootKey : directRunIds) {
      List<Run<?, ?>> children = downstreamMap.get(rootKey);
      if (children != null) {
        for (Run<?, ?> child : children) {
          String childKey = child.getExternalizableId();
          if (directRunByExtId.containsKey(childKey)) {
            CheckRun directRun = directRunByExtId.remove(childKey);
            directRun.setExternalId(AbstractCheckRunFactory.childId(rootKey, childKey));
          } else {
            Job<?, ?> childJob = child.getParent();
            checkRuns.computeIfAbsent(childJob, k -> new ArrayList<>()).add(
                createDownstreamCheckRun(ps, rootKey, child, childJob, stageCheckRuns));
          }
          if (traversed.add(childKey)) {
            traverseDownstream(ps, childKey, child, checkRuns,
                downstreamMap, traversed, directRunIds, directRunByExtId, stageCheckRuns, 1);
          }
        }
      }
    }
  }

  @SuppressWarnings("rawtypes")
  private Map<String, List<Run<?, ?>>> buildDownstreamMap() {
    Map<String, List<Run<?, ?>>> downstreamMap = new HashMap<>();
    try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
      for (Job<?, ?> job : jenkins.getAllItems(Job.class)) {
        collectDownstreamsOf(job, downstreamMap);
      }
    }
    return downstreamMap;
  }

  /**
   * Adds the builds of the job that an upstream build triggered to the map.
   *
   * <p>The builds of a job are loaded as they are iterated, and one that cannot be loaded — a
   * corrupt build.xml, say — makes the iterator throw instead of returning it. That build and
   * the older ones of its job are left out rather than failing the whole request: the newer
   * ones are already in the map, and a single unreadable build anywhere in the instance must
   * not leave every change without a check.
   */
  @SuppressWarnings("rawtypes")
  private void collectDownstreamsOf(
      Job<?, ?> job, Map<String, List<Run<?, ?>>> downstreamMap) {
    try {
      int count = 0;
      for (Run<?, ?> run : job.getBuilds()) {
        if (count++ >= MAX_RECENT_BUILDS_PER_JOB) {
          break;
        }
        if (run == null) {
          continue;
        }
        for (Cause cause : run.getCauses()) {
          if (cause instanceof Cause.UpstreamCause) {
            Cause.UpstreamCause uc = (Cause.UpstreamCause) cause;
            String upstreamKey =
                uc.getUpstreamProject() + "#" + uc.getUpstreamBuild();
            downstreamMap
                .computeIfAbsent(upstreamKey, k -> new ArrayList<>())
                .add(run);
          }
        }
      }
    } catch (RuntimeException e) {
      // The iteration throws where the build that cannot be loaded sits, so the older builds
      // of this job are left out; the newer ones are already in the map.
      LOG.warn("Skipping the builds of " + job.getFullName()
          + " from the one that cannot be loaded", e);
    }
  }

  @SuppressWarnings("rawtypes")
  private void traverseDownstream(
      PatchSetId ps,
      String upstreamKey,
      Run<?, ?> upstreamRun,
      Map<Job<?, ?>, List<CheckRun>> checkRuns,
      Map<String, List<Run<?, ?>>> downstreamMap,
      Set<String> traversed,
      Set<String> directRunIds,
      Map<String, CheckRun> directRunByExtId,
      List<Map.Entry<Job<?, ?>, CheckRun>> stageCheckRuns,
      int depth) {

    if (depth >= MAX_DOWNSTREAM_DEPTH) {
      LOG.warn(String.format(
          "Reached max downstream depth %d at run %s",
          MAX_DOWNSTREAM_DEPTH, upstreamKey));
      return;
    }

    List<Run<?, ?>> children = downstreamMap.get(upstreamKey);
    if (children == null) {
      return;
    }

    for (Run<?, ?> child : children) {
      String childKey = child.getExternalizableId();
      if (directRunByExtId.containsKey(childKey)) {
        CheckRun directRun = directRunByExtId.remove(childKey);
        directRun.setExternalId(AbstractCheckRunFactory.childId(upstreamKey, childKey));
      } else {
        Job<?, ?> childJob = child.getParent();
        checkRuns.computeIfAbsent(childJob, k -> new ArrayList<>()).add(
            createDownstreamCheckRun(ps, upstreamKey, child, childJob, stageCheckRuns));
      }
      if (traversed.add(childKey)) {
        traverseDownstream(ps, childKey, child, checkRuns,
            downstreamMap, traversed, directRunIds,
            directRunByExtId, stageCheckRuns, depth + 1);
      }
    }
  }

  @SuppressWarnings("rawtypes")
  private CheckRun createDownstreamCheckRun(
      PatchSetId ps,
      String upstreamKey,
      Run<?, ?> run,
      Job<?, ?> job,
      List<Map.Entry<Job<?, ?>, CheckRun>> stageCheckRuns) {

    String runId = run.getExternalizableId();
    String externalId = AbstractCheckRunFactory.childId(upstreamKey, runId);

    String runUrl = absoluteRunUrl(run);

    CheckRun checkRun = new CheckRun();
    checkRun.setChange(ps.changeId());
    checkRun.setPatchSet(ps.patchSetNumber());
    checkRun.setAttempt(1);
    checkRun.setExternalId(externalId);
    checkRun.setCheckName(job.getFullDisplayName());
    checkRun.setCheckDescription(job.getDescription());
    checkRun.setCheckLink(runUrl);
    checkRun.setStatus(AbstractCheckRunFactory.computeStatus(run));
    checkRun.setStatusDescription(run.getBuildStatusSummary().message);
    checkRun.setStatusLink(runUrl);
    checkRun.setLabelName(null);
    List<Action> actions = new ArrayList<>();
    String rerunUrl = runUrl + GerritTriggerRerunAction.PATH;
    actions.add(new RerunAction(false, rerunUrl));
    checkRun.setActions(actions);
    checkRun.setScheduledTimestamp(run.getTime().toInstant().toString());
    checkRun.setStartedTimestamp(
        Instant.ofEpochMilli(run.getStartTimeInMillis()).toString());
    checkRun.setFinishedTimestamp(
        AbstractCheckRunFactory.computeFinishedTimeStamp(run));

    checkRun.setResults(
        AbstractCheckRunFactory.computeCheckResults(jenkins, run, externalId, runUrl));
    addStageCheckRuns(ps, run, checkRun, job, stageCheckRuns);

    return checkRun;
  }
}
