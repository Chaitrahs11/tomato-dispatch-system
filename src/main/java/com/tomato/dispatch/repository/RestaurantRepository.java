package com.tomato.dispatch.repository;

import java.util.UUID;

import com.tomato.dispatch.entity.Restaurant;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RestaurantRepository extends JpaRepository<Restaurant, UUID> {
}
