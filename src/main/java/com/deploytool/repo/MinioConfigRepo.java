package com.deploytool.repo;

import com.deploytool.entity.MinioConfig;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MinioConfigRepo extends JpaRepository<MinioConfig, Long> {
}