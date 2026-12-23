package com.tomato.dispatch.entity;

import java.util.Objects;
import java.util.UUID;

import com.tomato.dispatch.model.UserRole;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;

@Entity
@Table(name = "riders")
public class Rider {

	@Id
	private UUID id;

	@MapsId
	@OneToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "id")
	private AppUser user;

	@Column(nullable = false)
	private int capacity;

	@Column(name = "active_assignments", nullable = false)
	private int activeAssignments;

	protected Rider() {
	}

	public Rider(AppUser user, int capacity) {
		this.user = Objects.requireNonNull(user, "user");
		if (user.getRole() != UserRole.RIDER) {
			throw new IllegalArgumentException("Rider requires a rider user");
		}
		if (capacity < 1) {
			throw new IllegalArgumentException("Rider capacity must be positive");
		}
		this.capacity = capacity;
	}

	public UUID getId() {
		return id;
	}

	public int getCapacity() {
		return capacity;
	}

	public int getActiveAssignments() {
		return activeAssignments;
	}
}
