package com.deploytool.repo;

import com.deploytool.entity.ServerNode;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ServerNodeRepo extends JpaRepository<ServerNode, Long> {
}
