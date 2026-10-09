package com.deploytool.repo;

import com.deploytool.entity.AppVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AppVersionRepo extends JpaRepository<AppVersion, Long> {

    List<AppVersion> findByServiceIdOrderByDeployTimeDesc(Long serviceId);

    Optional<AppVersion> findByServiceIdAndIsCurrentTrue(Long serviceId);

    long countByServiceId(Long serviceId);
}
