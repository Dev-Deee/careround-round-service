package com.dayo.careround.roundservice.audit;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/** A new endpoint fails here until somebody decides how it is audited, and names it in the right list. */
class EveryEndpointIsAuditedTest {

    // Opens the patient (or ward) through PatientAccess and records what it reads or changes.
    private static final Set<String> AUDITED = Set.of(
            "RoundController.create",
            "RoundController.patients",
            "RoundController.acknowledgeTask",
            "RoundController.startRound",
            "RoundController.endRound",
            "RoundPatientReviewController.getByRound",
            "RoundPatientReviewController.acknowledgeTasks",
            "RoundPatientReviewController.resolve",
            "NoteController.create",
            "NoteController.updateDraft",
            "NoteController.commit",
            "NoteController.addAddendum",
            "NoteController.getByPatient",
            "NoteController.getAddenda",
            "EmergencyEpisodeController.declare",
            "EmergencyEpisodeController.resolve",
            "EmergencyEpisodeController.getActive");

    // Nothing about a patient, with the reason.
    private static final Set<String> EXEMPT = Set.of(
            "AuditController.list",
            "AuditController.verify",
            "RoundController.list",
            "RoundController.getByPublicId");

    @Test
    void everyEndpointIsInOneOfTheLists() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<String> found = new TreeSet<>();
        for (var bean : scanner.findCandidateComponents("com.dayo.careround.roundservice")) {
            Class<?> controller = Class.forName(bean.getBeanClassName());
            if (controller.getProtectionDomain().getCodeSource().getLocation().getPath().contains("test-classes")) continue; // a stand-in of another test
            for (Method method : controller.getDeclaredMethods()) {
                if (AnnotatedElementUtils.hasAnnotation(method, RequestMapping.class)) found.add(controller.getSimpleName() + "." + method.getName());
            }
        }
        Set<String> listed = new TreeSet<>(AUDITED);
        listed.addAll(EXEMPT);
        assertThat(found).isEqualTo(listed);
    }
}
