package com.clinicagent.clinic.domain;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AlertRepository extends JpaRepository<Alert, Long> {

    List<Alert> findAllByOrderByCreatedAtDesc();

    List<Alert> findByActiveTrueOrderByCreatedAtDesc();

    List<Alert> findByActiveTrueAndCreatedByOrderByIdAsc(com.clinicagent.clinic.model.Actor createdBy);

    boolean existsByActiveTrueAndTypeAndDepartmentId(String type, Long departmentId);

    boolean existsByActiveTrueAndTypeAndDepartmentIsNull(String type);
}
