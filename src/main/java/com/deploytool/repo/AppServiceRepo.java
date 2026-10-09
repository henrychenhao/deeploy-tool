package com.deploytool.repo;

import com.deploytool.entity.AppService;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AppServiceRepo extends JpaRepository<AppService, Long> {

    List<AppService> findByServerIdOrderByName(Long serverId);
}
