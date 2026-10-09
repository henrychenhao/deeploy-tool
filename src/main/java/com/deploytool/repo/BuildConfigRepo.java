package com.deploytool.repo;

import com.deploytool.entity.BuildConfig;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BuildConfigRepo extends JpaRepository<BuildConfig, Long> {
}