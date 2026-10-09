package com.deploytool.repo;

import com.deploytool.entity.DeployRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeployRecordRepo extends JpaRepository<DeployRecord, Long> {

    Page<DeployRecord> findAllByOrderByStartTimeDesc(Pageable pageable);
}
