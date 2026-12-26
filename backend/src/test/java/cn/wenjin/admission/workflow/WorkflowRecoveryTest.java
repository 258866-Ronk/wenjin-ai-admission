package cn.wenjin.admission.workflow;

import cn.wenjin.admission.common.Jsons;
import cn.wenjin.admission.config.AppProperties;
import cn.wenjin.admission.conversation.ConversationRepository;
import cn.wenjin.admission.data.AdmissionDataRepository;
import cn.wenjin.admission.domain.Domain.AdvisorRunState;
import cn.wenjin.admission.domain.Domain.RunStatus;
import cn.wenjin.admission.domain.Domain.StudentProfile;
import cn.wenjin.admission.engine.RecommendationEngine;
import cn.wenjin.admission.engine.RiskEngine;
import cn.wenjin.admission.profile.ProfileService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkflowRecoveryTest {
    private final RunRepository runs = mock(RunRepository.class);
    private final RunEventStore events = mock(RunEventStore.class);
    private final ProfileService profiles = mock(ProfileService.class);
    private final StudentProfile profile = StudentProfile.empty("p", "u");
    private final AdmissionAdvisorWorkflow workflow = new AdmissionAdvisorWorkflow(
            profiles, mock(AdmissionDataRepository.class), mock(RecommendationEngine.class),
            mock(RiskEngine.class), mock(ReportGenerator.class), runs, events,
            mock(ConversationRepository.class), mock(StringRedisTemplate.class),
            new AppProperties(null, null, null, new AppProperties.Workflow(1, 10, false), null));

    @AfterEach
    void close() { workflow.close(); }

    private void restore(String json) {
        workflow.restoreAndExecute(new RunRepository.RecoverableRun("r", "c", "u", json));
    }

    @Test
    void queuedProfileCanRecoverWithoutCheckpoint() {
        when(profiles.completeness(any())).thenThrow(new IllegalStateException("profile service unavailable"));
        restore(Jsons.write(profile));
        verify(profiles).completeness(argThat(p -> "p".equals(p.id())));
        verify(runs).checkpoint(argThat(s -> s.status() == RunStatus.FAILED));
        verify(runs, never()).failRecovery(anyString(), anyString());
    }

    @Test
    void checkpointKeepsDatasetAndDoesNotReparseExecutionFailures() {
        var fields = new LinkedHashMap<>(Jsons.objectMap(Jsons.write(AdvisorRunState.initial("r", "c", profile))));
        fields.put("datasetVersion", "fixture-2025");
        doThrow(new IllegalStateException("database unavailable")).when(runs).checkpoint(any());
        assertThrows(IllegalStateException.class, () -> restore(Jsons.write(fields)));
        verify(runs, times(1)).reportByRun("r", "u");
        verify(runs, times(2)).checkpoint(argThat(s -> "fixture-2025".equals(s.datasetVersion())));
        verify(runs, never()).failRecovery(anyString(), anyString());
    }

    @Test
    void malformedSnapshotHasVisibleFailureAndNoProfileSideEffects() {
        when(runs.failRecovery(eq("r"), anyString())).thenReturn(true);
        restore("{broken");
        verify(events).publish(eq("r"), eq("run_failed"), argThat(payload ->
                "INVALID_SNAPSHOT".equals(((Map<?, ?>) payload).get("category"))));
        verifyNoInteractions(profiles);
    }

    @Test
    void wrongRunOrOwnerCannotResumeOrOverwriteTerminalResults() {
        restore(Jsons.write(AdvisorRunState.initial("other", "c", profile)));
        restore(Jsons.write(StudentProfile.empty("p", "other")));
        verify(runs, times(2)).failRecovery(eq("r"), anyString());
        verifyNoInteractions(profiles, events);
    }
}
