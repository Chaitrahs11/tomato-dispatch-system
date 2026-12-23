package com.tomato.dispatch.entity;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.tomato.dispatch.model.UserRole;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "app_users")
public class AppUser {

	@Id
	private UUID id;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 20)
	private UserRole role;

	@Column(length = 320)
	private String email;

	@Column(name = "password_hash")
	private String passwordHash;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected AppUser() {
	}

	public AppUser(UserRole role) {
		this.id = UUID.randomUUID();
		this.role = Objects.requireNonNull(role, "role");
		this.createdAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public UserRole getRole() {
		return role;
	}
}
