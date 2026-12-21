package com.tomato.dispatch.repository;

import java.util.UUID;

import com.tomato.dispatch.entity.Rider;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RiderRepository extends JpaRepository<Rider, UUID> {
}
