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
@Table(name = "restaurants")
public class Restaurant {

	@Id
	private UUID id;

	@MapsId
	@OneToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "id")
	private AppUser user;

	@Column(nullable = false)
	private double latitude;

	@Column(nullable = false)
	private double longitude;

	protected Restaurant() {
	}

	public Restaurant(AppUser user, double latitude, double longitude) {
		this.user = Objects.requireNonNull(user, "user");
		if (user.getRole() != UserRole.RESTAURANT) {
			throw new IllegalArgumentException("Restaurant requires a restaurant user");
		}
		if (!Double.isFinite(latitude) || latitude < -90 || latitude > 90
				|| !Double.isFinite(longitude) || longitude < -180 || longitude > 180) {
			throw new IllegalArgumentException("Invalid restaurant coordinates");
		}
		this.latitude = latitude;
		this.longitude = longitude;
	}

	public UUID getId() {
		return id;
	}

	public double getLatitude() {
		return latitude;
	}

	public double getLongitude() {
		return longitude;
	}
}
