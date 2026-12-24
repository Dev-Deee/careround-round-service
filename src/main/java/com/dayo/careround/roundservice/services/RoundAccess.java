package com.dayo.careround.roundservice.services;

import com.dayo.careround.roundservice.audit.PatientAccess;
import com.dayo.careround.roundservice.audit.PatientWards;
import com.dayo.careround.roundservice.data.repositories.RoundPatientReviewRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Opening a round opens its ward and every patient on it, each judged by their own ward. */
@Component
@RequiredArgsConstructor
public class RoundAccess {

    private final RoundService roundService;
    private final RoundPatientReviewRepository reviewRepository;
    private final PatientAccess access;
    private final PatientWards wards;

    /** Outside any transaction. */
    public Map<UUID, UUID> open(UUID roundPublicId) {
        access.openWard(roundService.wardOf(roundPublicId));
        Map<UUID, UUID> patients = new LinkedHashMap<>();
        reviewRepository.findPatientsAndWards(roundPublicId).forEach(row -> patients.put((UUID) row[0], (UUID) row[1]));
        wards.complete(patients);
        patients.forEach(access::open);
        return patients;
    }

    public void read(UUID roundPublicId) {
        Map<UUID, UUID> patients = open(roundPublicId);
        access.readWard("REVIEW", roundService.wardOf(roundPublicId));
        patients.keySet().forEach(patient -> access.read("REVIEW", null, patient));
    }
}
