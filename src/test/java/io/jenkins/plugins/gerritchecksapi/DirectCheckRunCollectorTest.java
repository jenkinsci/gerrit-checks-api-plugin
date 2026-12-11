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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.inject.Provider;
import hudson.model.Cause;
import hudson.model.Job;
import hudson.model.ParametersAction;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.StringParameterValue;
import hudson.util.RunList;
import io.jenkins.plugins.gerritchecksapi.rest.AbstractCheckRunFactory;
import io.jenkins.plugins.gerritchecksapi.rest.CheckRun;
import io.jenkins.plugins.gerritchecksapi.rest.GerritMultiBranchCheckRunFactory;
import io.jenkins.plugins.gerritchecksapi.rest.GerritTriggerCheckRunFactory;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.lucene.search.FreeTextSearchItemImplementation;
import org.jenkinsci.plugins.lucene.search.databackend.SearchBackendManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.MockitoAnnotations;

@SuppressWarnings({"rawtypes", "unchecked"})
class DirectCheckRunCollectorTest {

  @Mock private Jenkins jenkins;
  @Mock private Provider<SearchBackendManager> managerProvider;
  @Mock private SearchBackendManager manager;
  @Mock private GerritTriggerCheckRunFactory triggerFactory;
  @Mock private GerritMultiBranchCheckRunFactory multiBranchFactory;

  private DirectCheckRunCollector collector;

  @BeforeEach
  void setUp() {
    MockitoAnnotations.openMocks(this);
    when(managerProvider.get()).thenReturn(manager);
    when(jenkins.getRootUrl()).thenReturn("http://jenkins/");
    collector = new DirectCheckRunCollector(
        jenkins, managerProvider, triggerFactory, multiBranchFactory);
  }

  // --- helpers ---

  /** Parameters as set by gerrit-trigger on every build it triggers. */
  private static ParametersAction gerritParameters(String eventType) {
    return new ParametersAction(
        new StringParameterValue("GERRIT_EVENT_TYPE", eventType));
  }

  private Run mockRun(String fullJobName, int buildNumber, Job parentJob) {
    return mockRun(fullJobName, buildNumber, parentJob,
        gerritParameters("patchset-created"));
  }

  private Run mockRun(String fullJobName, int buildNumber, Job parentJob,
      ParametersAction parameters) {
    Run run = mock(Run.class);
    when(run.getAction(ParametersAction.class)).thenReturn(parameters);
    when(run.getExternalizableId()).thenReturn(fullJobName + "#" + buildNumber);
    when(run.getNumber()).thenReturn(buildNumber);
    when(run.getParent()).thenReturn(parentJob);
    when(run.getUrl()).thenReturn("job/" + fullJobName + "/" + buildNumber + "/");
    when(run.getTime()).thenReturn(new Date(1_000_000L));
    when(run.getStartTimeInMillis()).thenReturn(1_000_500L);
    when(run.getDuration()).thenReturn(500L);
    when(run.getEstimatedDuration()).thenReturn(600L);
    when(run.hasntStartedYet()).thenReturn(false);
    when(run.isBuilding()).thenReturn(false);
    when(run.getResult()).thenReturn(Result.SUCCESS);
    when(run.getBuildStatusSummary()).thenReturn(new Run.Summary(false, "stable"));
    return run;
  }

  private Job mockJob(String fullName, String displayName) {
    Job job = mock(Job.class);
    when(job.getFullName()).thenReturn(fullName);
    when(job.getDisplayName()).thenReturn(displayName);
    when(job.getFullDisplayName()).thenReturn("my-folder » " + displayName);
    when(job.getDescription()).thenReturn("description of " + displayName);
    return job;
  }

  /** Pre-create cause — UpstreamCause ctor internally calls run.getNumber()
   *  which must not happen inside a when().thenReturn() chain. */
  private Cause.UpstreamCause upstreamCause(Run run) {
    return new Cause.UpstreamCause(run);
  }

  /**
   * Sets job.getBuilds() to return a RunList containing the given runs.
   * Must use doReturn+RunList mock because RunList.iterator() is final
   * and RunList add() is unsupported on the real class.
   */
  private void setJobBuilds(Job job, Run... runs) {
    RunList list = mock(RunList.class);
    doReturn(List.of(runs).iterator()).when(list).iterator();
    doReturn(list).when(job).getBuilds();
  }

  private FreeTextSearchItemImplementation mockHit(
      String projectName, String searchName, String  buildNumber) {
    return new FreeTextSearchItemImplementation(
        searchName, projectName, new String[0],
          String.format("%s/%s/%s/", "http://jenkins.localhost",  projectName, buildNumber == null ? searchName : buildNumber),
          false);
  }
  private FreeTextSearchItemImplementation mockHit(
        String projectName, String searchName) {
    return mockHit(projectName, searchName, searchName.contains("#") ? searchName.split("#")[1] : null);
  }

  private CheckRun createPlainCheckRun(int change, int patchset, String externalId) {
    CheckRun cr = new CheckRun();
    cr.setChange(change);
    cr.setPatchSet(patchset);
    cr.setExternalId(externalId);
    cr.setAttempt(1);
    return cr;
  }

  // --- tests ---

  @ParameterizedTest
  @CsvSource({
      "trigger-job, #2005",
      "trigger-job, #2005 example-project",
      "trigger-job, example-project",
      "folder/trigger-job, #2005",
      "folder/trigger-job, #2005 example-project",
      "folder/trigger-job, example-project"
  })
  void collectFor_displayNameDoesNotAffectBuildLookup(String projectName, String displayName) {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    Job job = mockJob(projectName, "trigger-job");
    Run run = mockRun(projectName, 2005, job);
    when(jenkins.getItemByFullName(projectName, Job.class)).thenReturn(job);
    when(job.getBuild("2005")).thenReturn(run);

    // Lucene returns project full name + display name, and the numeric Run.getUrl().
    FreeTextSearchItemImplementation hit = new FreeTextSearchItemImplementation(
        projectName + displayName, projectName, new String[0],
        "job/" + projectName.replace("/", "/job/") + "/2005/", false);
    when(manager.getHits(anyString(), anyBoolean())).thenReturn(List.of(hit));
    CheckRun checkRun = createPlainCheckRun(1, 1, projectName + "#2005");
    when(triggerFactory.create(any(), eq(job), eq(run), eq(1))).thenReturn(checkRun);

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(Map.of(job, List.of(checkRun)), result);
    verify(triggerFactory).create(any(), eq(job), eq(run), eq(1));
    verify(job).getBuild("2005");
  }

  @Test
  void collectFor_noPluginsInstalled_returnsEmpty() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(null);
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));
    assertTrue(result.isEmpty());
  }

  @Test
  void collectFor_oneDirectRun_noDownstream_returnsOneRun() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run run = mockRun("trigger-job", 5, job);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(run);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(1, result.size());
    assertEquals("trigger-job#5", result.get(job).get(0).getExternalId());
  }

  @Test
  void collectFor_oneDirectRun_buildNumber_fallback() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run run = mockRun("trigger-job", 5, job);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job","trigger-job", "5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(run);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(1, result.size());
    assertEquals("trigger-job#5", result.get(job).get(0).getExternalId());
  }

  @Test
  void collectFor_gerritTrigger_queriesThePatchsetRefOnly() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run run = mockRun("trigger-job", 5, job);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(run);
    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    collector.collectFor(PatchSetId.create(1, 1));

    ArgumentCaptor<String> queryCaptor = ArgumentCaptor.forClass(String.class);
    verify(manager).getHits(queryCaptor.capture(), anyBoolean());
    assertEquals("p:\"refs/changes/01/1/1\"", queryCaptor.getValue(),
        "The change-merged event is filtered on the parameter, not in the query, which "
            + "matches its words anywhere in the build parameters");
  }

  @Test
  void collectFor_changeMergedRun_isIgnored() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run run = mockRun("trigger-job", 5, job, gerritParameters("change-merged"));

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(run);

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertTrue(result.isEmpty(),
        "Runs triggered by the change-merged event must not be collected");
  }

  @Test
  void collectFor_patchsetRunWhoseParametersMentionChangeMerged_isCollected() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run run = mockRun("trigger-job", 5, job, new ParametersAction(
        new StringParameterValue("GERRIT_EVENT_TYPE", "patchset-created"),
        new StringParameterValue("GERRIT_CHANGE_SUBJECT",
            "GerritClient: Avoid to fail if the change was merged")));

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(run);
    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(1, result.size(),
        "A patchset-created run must not be excluded because its parameters mention "
            + "the change-merged event");
  }

  @Test
  void collectFor_runWithoutGerritEventTypeParameter_isIgnored() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    // Manually triggered (or parameter-propagated) pipeline that stores the
    // change ref in a parameter but was not triggered by a Gerrit event.
    Job job = mockJob("parameterized-job", "parameterized-job");
    Run run = mockRun("parameterized-job", 7, job,
        new ParametersAction(
            new StringParameterValue("GERRIT_REFSPEC", "refs/changes/01/1/1")));

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("parameterized-job", "parameterized-job#7")));
    when(jenkins.getItemByFullName("parameterized-job", Job.class)).thenReturn(job);
    when(job.getBuild("7")).thenReturn(run);

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertTrue(result.isEmpty(),
        "Runs without a GERRIT_EVENT_TYPE parameter must not be collected");
  }

  @Test
  void collectFor_runWithEmptyGerritEventTypeParameter_isIgnored() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("parameterized-job", "parameterized-job");
    Run run = mockRun("parameterized-job", 7, job, gerritParameters(""));

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("parameterized-job", "parameterized-job#7")));
    when(jenkins.getItemByFullName("parameterized-job", Job.class)).thenReturn(job);
    when(job.getBuild("7")).thenReturn(run);

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertTrue(result.isEmpty(),
        "Runs with an empty GERRIT_EVENT_TYPE parameter must not be collected");
  }

  @Test
  void collectFor_runWithGerritEventTypeParameter_isCollected() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run run = mockRun("trigger-job", 5, job, gerritParameters("comment-added"));

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(run);
    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(1, result.size());
    assertEquals("trigger-job#5", result.get(job).get(0).getExternalId());
  }

  @Test
  void collectFor_oneDownstream_notInLucene_createsCheckRun() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job upstreamJob = mockJob("trigger-job", "trigger-job");
    Run upstreamRun = mockRun("trigger-job", 5, upstreamJob);

    Job downstreamJob = mockJob("downstream-job", "downstream-job");
    Run downstreamRun = mockRun("downstream-job", 3, downstreamJob);

    // Pre-create all objects that call mock methods BEFORE any when() chain
    Cause.UpstreamCause downstreamCause = upstreamCause(upstreamRun);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(upstreamJob);
    when(upstreamJob.getBuild("5")).thenReturn(upstreamRun);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    when(downstreamRun.getCauses()).thenReturn(Collections.singletonList(downstreamCause));
    setJobBuilds(downstreamJob, downstreamRun);
    when(jenkins.getAllItems(Job.class)).thenReturn(Collections.singletonList(downstreamJob));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(2, result.size());
    List<CheckRun> downstreamChecks = result.get(downstreamJob);
    assertNotNull(downstreamChecks);
    assertEquals(1, downstreamChecks.size());
    assertEquals("{\"parent\":\"trigger-job#5\",\"run\":\"downstream-job#3\"}",
        downstreamChecks.get(0).getExternalId());
    assertEquals("my-folder » downstream-job", downstreamChecks.get(0).getCheckName());
  }

  @Test
  void collectFor_downstreamAlsoInLucene_updatesExternalId_noDuplicate() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job upstreamJob = mockJob("trigger-job", "trigger-job");
    Run upstreamRun = mockRun("trigger-job", 5, upstreamJob);

    Job downstreamJob = mockJob("downstream-job", "downstream-job");
    Run downstreamRun = mockRun("downstream-job", 3, downstreamJob);

    // Pre-create BEFORE any when() chain
    Cause.UpstreamCause downstreamCause = upstreamCause(upstreamRun);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(List.of(
            mockHit("trigger-job", "trigger-job#5"),
            mockHit("downstream-job", "downstream-job#3")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(upstreamJob);
    when(jenkins.getItemByFullName("downstream-job", Job.class)).thenReturn(downstreamJob);
    when(upstreamJob.getBuild("5")).thenReturn(upstreamRun);
    when(downstreamJob.getBuild("3")).thenReturn(downstreamRun);

    CheckRun upstreamCR = createPlainCheckRun(1, 1, "trigger-job#5");
    CheckRun downstreamCR = createPlainCheckRun(1, 1, "downstream-job#3");
    when(triggerFactory.create(any(), eq(upstreamJob), eq(upstreamRun), anyInt()))
        .thenReturn(upstreamCR);
    when(triggerFactory.create(any(), eq(downstreamJob), eq(downstreamRun), anyInt()))
        .thenReturn(downstreamCR);

    when(downstreamRun.getCauses()).thenReturn(Collections.singletonList(downstreamCause));
    setJobBuilds(downstreamJob, downstreamRun);
    when(jenkins.getAllItems(Job.class)).thenReturn(Collections.singletonList(downstreamJob));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    List<CheckRun> downstreamChecks = result.get(downstreamJob);
    assertNotNull(downstreamChecks);
    assertEquals(1, downstreamChecks.size(),
        "Should have exactly one CheckRun — no duplicate");
    assertEquals("{\"parent\":\"trigger-job#5\",\"run\":\"downstream-job#3\"}",
        downstreamChecks.get(0).getExternalId());
  }

  @Test
  void collectFor_deepChain_allDownstreamsDiscovered() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    // A -> B -> C
    Job jobA = mockJob("job-a", "job-a");
    Run runA = mockRun("job-a", 1, jobA);

    Job jobB = mockJob("job-b", "job-b");
    Run runB = mockRun("job-b", 2, jobB);

    Job jobC = mockJob("job-c", "job-c");
    Run runC = mockRun("job-c", 3, jobC);

    // Pre-create ALL causes BEFORE any when() chain
    Cause.UpstreamCause causeB = upstreamCause(runA);
    Cause.UpstreamCause causeC = upstreamCause(runB);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("job-a", "job-a#1")));
    when(jenkins.getItemByFullName("job-a", Job.class)).thenReturn(jobA);
    when(jobA.getBuild("1")).thenReturn(runA);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "job-a#1"));

    when(runB.getCauses()).thenReturn(Collections.singletonList(causeB));
    when(runC.getCauses()).thenReturn(Collections.singletonList(causeC));
    setJobBuilds(jobB, runB);
    setJobBuilds(jobC, runC);
    when(jenkins.getAllItems(Job.class)).thenReturn(List.of(jobB, jobC));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(3, result.size(), "Should have runs for A, B, and C");
    assertEquals("{\"parent\":\"job-a#1\",\"run\":\"job-b#2\"}",
        result.get(jobB).get(0).getExternalId());
    assertEquals("{\"parent\":\"job-b#2\",\"run\":\"job-c#3\"}",
        result.get(jobC).get(0).getExternalId());
  }

  @Test
  void collectFor_noLuceneHits_returnsEmpty() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);
    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.emptyList());

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));
    assertTrue(result.isEmpty());
  }

  @Test
  void collectFor_downstreamRerunAction_alwaysAdded() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job upstreamJob = mockJob("trigger-job", "trigger-job");
    Run upstreamRun = mockRun("trigger-job", 5, upstreamJob);

    Job downstreamJob = mockJob("downstream-job", "downstream-job");
    Run downstreamRun = mockRun("downstream-job", 3, downstreamJob);

    // Pre-create BEFORE any when() chain
    Cause.UpstreamCause downstreamCause = upstreamCause(upstreamRun);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(upstreamJob);
    when(upstreamJob.getBuild("5")).thenReturn(upstreamRun);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    when(downstreamRun.getCauses()).thenReturn(Collections.singletonList(downstreamCause));
    setJobBuilds(downstreamJob, downstreamRun);
    when(jenkins.getAllItems(Job.class)).thenReturn(Collections.singletonList(downstreamJob));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    List<CheckRun> downstreamChecks = result.get(downstreamJob);
    assertNotNull(downstreamChecks);
    assertEquals(1, downstreamChecks.get(0).getActions().size(),
        "Downstream CheckRun should always have a rerun action");
    assertFalse(downstreamChecks.get(0).getActions().get(0).isDisabled(),
        "Rerun action should be enabled");
    assertEquals(
        "http://jenkins/job/downstream-job/3/gerrit-trigger-retrigger-this/index",
        downstreamChecks.get(0).getActions().get(0).getUrl(),
        "Rerun URL should point to the retrigger index route of the run");
  }

  @Test
  void collectFor_bothPluginsInstalled_mergesResults() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(mock(hudson.Plugin.class));

    Job jobA = mockJob("trigger-job", "trigger-job");
    Run runA = mockRun("trigger-job", 1, jobA);

    Job jobB = mockJob("multibranch-job", "multibranch-job");
    Run runB = mockRun("multibranch-job/main", 1, jobB);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(
            Collections.singletonList(mockHit("trigger-job", "trigger-job#1")),
            Collections.singletonList(mockHit("multibranch-job", "multibranch-job/main#1")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(jobA);
    when(jenkins.getItemByFullName("multibranch-job", Job.class)).thenReturn(jobB);
    when(jobA.getBuild("1")).thenReturn(runA);
    when(jobB.getBuild("1")).thenReturn(runB);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#1"));
    when(multiBranchFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "multibranch-job/main#1"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));
    assertEquals(2, result.size());
  }

  // --- regression: normal use cases that must not break ---

  @Test
  void collectFor_gerritTriggerMultipleAttempts_sequentialNumbers() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run run5 = mockRun("trigger-job", 5, job);
    Run run12 = mockRun("trigger-job", 12, job);

    // Return hits in reverse order — collector must sort by build number
    when(manager.getHits(anyString(), anyBoolean())).thenReturn(List.of(
        mockHit("trigger-job", "trigger-job#12"),
        mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(run5);
    when(job.getBuild("12")).thenReturn(run12);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"),
                    createPlainCheckRun(1, 1, "trigger-job#12"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(1, result.size());
    assertEquals(2, result.get(job).size());

    // Verify factory was called with attempt=1 for build#5, attempt=2 for build#12
    verify(triggerFactory).create(any(), any(), eq(run5), eq(1));
    verify(triggerFactory).create(any(), any(), eq(run12), eq(2));
  }

  @Test
  void collectFor_gerritTriggerMultipleJobs_perJobGrouping() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job jobA = mockJob("job-a", "job-a");
    Run runA = mockRun("job-a", 1, jobA);
    Job jobB = mockJob("job-b", "job-b");
    Run runB = mockRun("job-b", 3, jobB);

    when(manager.getHits(anyString(), anyBoolean())).thenReturn(List.of(
        mockHit("job-a", "job-a#1"),
        mockHit("job-b", "job-b#3")));
    when(jenkins.getItemByFullName("job-a", Job.class)).thenReturn(jobA);
    when(jenkins.getItemByFullName("job-b", Job.class)).thenReturn(jobB);
    when(jobA.getBuild("1")).thenReturn(runA);
    when(jobB.getBuild("3")).thenReturn(runB);

    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "job-a#1"),
                    createPlainCheckRun(1, 1, "job-b#3"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(2, result.size());
    assertTrue(result.containsKey(jobA));
    assertTrue(result.containsKey(jobB));
    assertEquals(1, result.get(jobA).size());
    assertEquals(1, result.get(jobB).size());
  }

  @Test
  void collectFor_gerritMultiBranch_passesRunNumberAsAttempt() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(null);
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(mock(hudson.Plugin.class));

    Job job = mockJob("mbp/branch", "mbp");
    Run run = mockRun("mbp/branch", 7, job);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("mbp/branch", "mbp/branch#7")));
    when(jenkins.getItemByFullName("mbp/branch", Job.class)).thenReturn(job);
    when(job.getBuild("7")).thenReturn(run);

    when(multiBranchFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "mbp/branch#7"));

    collector.collectFor(PatchSetId.create(42, 3));

    // gerrit-code-review factory should receive run.getNumber() (=7) as attempt
    verify(multiBranchFactory).create(any(), any(), eq(run), eq(7));
  }

  @Test
  void collectFor_ofTheNewestBuildOnly_asksForItsStages() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("trigger-job", "trigger-job");
    Run replaced = mockRun("trigger-job", 4, job);
    Run newest = mockRun("trigger-job", 5, job);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(
            List.of(
                mockHit("trigger-job", "trigger-job#4"),
                mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(job);
    when(job.getBuild("4")).thenReturn(replaced);
    when(job.getBuild("5")).thenReturn(newest);
    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));

    try (MockedStatic<AbstractCheckRunFactory> factory = mockStatic(AbstractCheckRunFactory.class)) {
      factory
          .when(
              () ->
                  AbstractCheckRunFactory.computeStageCheckRuns(
                      any(), any(), any(), any(), any()))
          .thenReturn(Collections.singletonList(createPlainCheckRun(1, 1, "stage")));

      collector.collectFor(PatchSetId.create(1, 1));

      // The stage of the build a rerun replaced would be reported as the current
      // stage of its name, of a stage the build that replaced it does not have.
      factory.verify(
          () ->
              AbstractCheckRunFactory.computeStageCheckRuns(
                  any(), any(), any(), any(), any()),
          times(1));
      factory.verify(
          () ->
              AbstractCheckRunFactory.computeStageCheckRuns(
                  any(), any(), eq(newest), any(), any()));
    }
  }

  @Test
  void collectFor_gerritMultiBranch_asksForTheStagesOfTheNewestBuildOnly() {
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(null);
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(mock(hudson.Plugin.class));

    Job job = mockJob("mbp/branch", "mbp");
    Run older = mockRun("mbp/branch", 5, job);
    Run newest = mockRun("mbp/branch", 7, job);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(
            List.of(
                mockHit("mbp/branch", "mbp/branch#7"),
                mockHit("mbp/branch", "mbp/branch#5")));
    when(jenkins.getItemByFullName("mbp/branch", Job.class)).thenReturn(job);
    when(job.getBuild("5")).thenReturn(older);
    when(job.getBuild("7")).thenReturn(newest);
    when(multiBranchFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "mbp/branch#7"));

    try (MockedStatic<AbstractCheckRunFactory> factory = mockStatic(AbstractCheckRunFactory.class)) {
      factory
          .when(
              () ->
                  AbstractCheckRunFactory.computeStageCheckRuns(
                      any(), any(), any(), any(), any()))
          .thenReturn(Collections.singletonList(createPlainCheckRun(1, 1, "stage")));

      collector.collectFor(PatchSetId.create(42, 3));

      // The builds of a multibranch job are not handed over in order, the newest
      // one is the one with the highest number.
      factory.verify(
          () ->
              AbstractCheckRunFactory.computeStageCheckRuns(
                  any(), any(), any(), any(), any()),
          times(1));
      factory.verify(
          () ->
              AbstractCheckRunFactory.computeStageCheckRuns(
                  any(), any(), eq(newest), any(), any()));
    }
  }

  @Test
  void collectFor_searchBackendManagerNull_throwsMissingDependencyException() {
    when(managerProvider.get()).thenReturn(null);
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));

    assertThrows(MissingDependencyException.class,
        () -> collector.collectFor(PatchSetId.create(1, 1)));
  }

  @Test
  void patchSetId_toRef_correctFormat() {
    // Change 123, patchset 5 → refs/changes/23/123/5
    assertEquals("23/123/5", PatchSetId.create(123, 5).toRef());
    // Single digit change: 7, patchset 1 → refs/changes/07/7/1
    assertEquals("07/7/1", PatchSetId.create(7, 1).toRef());
    // Large change: 12345, patchset 3 → refs/changes/45/12345/3
    assertEquals("45/12345/3", PatchSetId.create(12345, 3).toRef());
  }

  @Test
  void patchSetId_equalsAndHashCode() {
    PatchSetId a1 = PatchSetId.create(1, 1);
    PatchSetId a2 = PatchSetId.create(1, 1);
    PatchSetId b = PatchSetId.create(1, 2);
    PatchSetId c = PatchSetId.create(2, 1);

    assertEquals(a1, a2);
    assertEquals(a1.hashCode(), a2.hashCode());
    assertEquals(a1, a1);
    // Not equal to null or different type
    org.junit.jupiter.api.Assertions.assertNotEquals(a1, null);
    org.junit.jupiter.api.Assertions.assertNotEquals(a1, "string");
    // Different patchset
    org.junit.jupiter.api.Assertions.assertNotEquals(a1, b);
    // Different change
    org.junit.jupiter.api.Assertions.assertNotEquals(a1, c);
  }

  @Test
  void queryRuns_jobNotFoundByLucene_isSkipped() {
    // A hit of a project that no longer exists costs its own run and nothing else: failing
    // the request over it would leave the change without a single check.
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("ghost-job", "ghost-job#1")));
    when(jenkins.getItemByFullName("ghost-job", Job.class)).thenReturn(null);

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertTrue(result.isEmpty());
  }

  @Test
  void queryRuns_buildNotFoundByLucene_isSkipped() {
    // Lucene hit references a build that no longer exists (stale index).
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job job = mockJob("real-job", "real-job");
    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("real-job", "real-job#99")));
    when(jenkins.getItemByFullName("real-job", Job.class)).thenReturn(job);
    when(job.getBuild("99")).thenReturn(null);

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertTrue(result.isEmpty());
  }

  @Test
  void queryRuns_buildThatCannotBeLoaded_isSkipped() {
    // A build whose build.xml is corrupt throws while it is loaded instead of being
    // returned; the other runs of the patchset are still collected.
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job badJob = mockJob("mend-report", "mend-report");
    Job goodJob = mockJob("real-job", "real-job");
    Run goodRun = mockRun("real-job", 7, goodJob);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(List.of(
            mockHit("mend-report", "mend-report#160"),
            mockHit("real-job", "real-job#7")));
    when(jenkins.getItemByFullName("mend-report", Job.class)).thenReturn(badJob);
    when(jenkins.getItemByFullName("real-job", Job.class)).thenReturn(goodJob);
    when(badJob.getBuild("160"))
        .thenThrow(new IllegalStateException("Possibly corrupt build.xml"));
    when(goodJob.getBuild("7")).thenReturn(goodRun);
    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "real-job#7"));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(1, result.size());
    assertEquals("real-job#7", result.get(goodJob).get(0).getExternalId());
  }

  @Test
  void collectFor_aDownstreamJobWhoseBuildsCannotBeLoaded_isSkipped() {
    // One unreadable build in a downstream job must not take the other jobs, and the
    // checks of the patchset, down with it.
    when(jenkins.getPlugin("gerrit-trigger")).thenReturn(mock(hudson.Plugin.class));
    when(jenkins.getPlugin("gerrit-code-review")).thenReturn(null);

    Job upstreamJob = mockJob("trigger-job", "trigger-job");
    Run upstreamRun = mockRun("trigger-job", 5, upstreamJob);

    Job corruptJob = mockJob("mend-report", "mend-report");
    RunList corruptBuilds = mock(RunList.class);
    doThrow(new IllegalStateException("Possibly corrupt build.xml"))
        .when(corruptBuilds).iterator();
    doReturn(corruptBuilds).when(corruptJob).getBuilds();

    Job downstreamJob = mockJob("downstream-job", "downstream-job");
    Run downstreamRun = mockRun("downstream-job", 3, downstreamJob);
    Cause.UpstreamCause downstreamCause = upstreamCause(upstreamRun);

    when(manager.getHits(anyString(), anyBoolean()))
        .thenReturn(Collections.singletonList(mockHit("trigger-job", "trigger-job#5")));
    when(jenkins.getItemByFullName("trigger-job", Job.class)).thenReturn(upstreamJob);
    when(upstreamJob.getBuild("5")).thenReturn(upstreamRun);
    when(triggerFactory.create(any(), any(), any(), anyInt()))
        .thenReturn(createPlainCheckRun(1, 1, "trigger-job#5"));
    when(downstreamRun.getCauses()).thenReturn(Collections.singletonList(downstreamCause));
    setJobBuilds(downstreamJob, downstreamRun);
    when(jenkins.getAllItems(Job.class)).
        thenReturn(List.of(corruptJob, downstreamJob));

    Map<Job<?, ?>, List<CheckRun>> result = collector.collectFor(PatchSetId.create(1, 1));

    assertEquals(2, result.size());
    assertNotNull(result.get(downstreamJob));
    assertEquals(1, result.get(downstreamJob).size());
  }
}
