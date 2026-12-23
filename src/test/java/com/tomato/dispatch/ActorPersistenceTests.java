package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;

import com.tomato.dispatch.entity.AppUser;
import com.tomato.dispatch.entity.Restaurant;
import com.tomato.dispatch.entity.Rider;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.repository.AppUserRepository;
import com.tomato.dispatch.repository.RestaurantRepository;
import com.tomato.dispatch.repository.RiderRepository;
import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
@Transactional
class ActorPersistenceTests {

	@Autowired
	private AppUserRepository users;

	@Autowired
	private RestaurantRepository restaurants;

	@Autowired
	private RiderRepository riders;

	@Autowired
	private EntityManager entityManager;

	@Test
	void persistsAndLoadsActorsWithTheirUserIds() {
		AppUser restaurantUser = users.saveAndFlush(new AppUser(UserRole.RESTAURANT));
		AppUser riderUser = users.saveAndFlush(new AppUser(UserRole.RIDER));
		UUID restaurantId = restaurantUser.getId();
		UUID riderId = riderUser.getId();

		restaurants.save(new Restaurant(restaurantUser, 12.9716, 77.5946));
		riders.save(new Rider(riderUser, 2));
		entityManager.flush();
		entityManager.clear();

		Restaurant restaurant = restaurants.findById(restaurantId).orElseThrow();
		Rider rider = riders.findById(riderId).orElseThrow();
		assertEquals(UserRole.RESTAURANT, users.findById(restaurantId).orElseThrow().getRole());
		assertEquals(UserRole.RIDER, users.findById(riderId).orElseThrow().getRole());
		assertEquals(12.9716, restaurant.getLatitude());
		assertEquals(77.5946, restaurant.getLongitude());
		assertEquals(2, rider.getCapacity());
		assertEquals(0, rider.getActiveAssignments());
	}

	@Test
	void rejectsInvalidActorData() {
		AppUser customer = new AppUser(UserRole.CUSTOMER);
		assertThrows(IllegalArgumentException.class, () -> new Rider(customer, 1));
		assertThrows(IllegalArgumentException.class, () -> new Restaurant(customer, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rider(new AppUser(UserRole.RIDER), 0));
		assertThrows(IllegalArgumentException.class,
				() -> new Restaurant(new AppUser(UserRole.RESTAURANT), Double.NaN, 0));
		assertThrows(IllegalArgumentException.class,
				() -> new Restaurant(new AppUser(UserRole.RESTAURANT), 0, 181));
	}
}
