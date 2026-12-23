package com.tomato.dispatch.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.tomato.dispatch.dto.EvalActorsRequest;
import com.tomato.dispatch.dto.EvalActorsResponse;
import com.tomato.dispatch.dto.EvalActorsResponse.Actor;
import com.tomato.dispatch.dto.EvalActorsResponse.RiderActor;
import com.tomato.dispatch.entity.AppUser;
import com.tomato.dispatch.entity.Restaurant;
import com.tomato.dispatch.entity.Rider;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.repository.AppUserRepository;
import com.tomato.dispatch.repository.RestaurantRepository;
import com.tomato.dispatch.repository.RiderLocationStore;
import com.tomato.dispatch.repository.RiderRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@ConditionalOnProperty(name = "tomato.eval.enabled", havingValue = "true")
public class EvalActorsService {

	private static final Logger log = LoggerFactory.getLogger(EvalActorsService.class);

	private final AppUserRepository users;
	private final RestaurantRepository restaurants;
	private final RiderRepository riders;
	private final RiderLocationStore locations;
	private final JwtTokenService tokens;

	public EvalActorsService(AppUserRepository users, RestaurantRepository restaurants, RiderRepository riders,
			RiderLocationStore locations, JwtTokenService tokens) {
		this.users = users;
		this.restaurants = restaurants;
		this.riders = riders;
		this.locations = locations;
		this.tokens = tokens;
	}

	@Transactional
	public EvalActorsResponse create(EvalActorsRequest request) {
		List<UUID> locationIds = new ArrayList<>();
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCompletion(int status) {
				if (status != STATUS_COMMITTED) {
					try {
						locations.remove(locationIds);
					}
					catch (DataAccessException ex) {
						log.error("Failed to remove evaluation rider locations after transaction rollback", ex);
					}
				}
			}
		});

		List<RiderActor> riderActors = new ArrayList<>();
		List<Actor> restaurantActors = new ArrayList<>();
		List<Actor> customerActors = new ArrayList<>();

		for (int i = 0; i < request.riders(); i++) {
			AppUser user = users.save(new AppUser(UserRole.RIDER));
			riders.save(new Rider(user, request.riderCapacity()));
			locationIds.add(user.getId());
			locations.save(user.getId(), request.near().lat(), request.near().lng());
			riderActors.add(new RiderActor(user.getId(), tokens.issue(user.getId(), UserRole.RIDER),
					request.riderCapacity()));
		}
		for (int i = 0; i < request.restaurants(); i++) {
			AppUser user = users.save(new AppUser(UserRole.RESTAURANT));
			restaurants.save(new Restaurant(user, request.near().lat(), request.near().lng()));
			restaurantActors.add(new Actor(user.getId(), tokens.issue(user.getId(), UserRole.RESTAURANT)));
		}
		for (int i = 0; i < request.customers(); i++) {
			AppUser user = users.save(new AppUser(UserRole.CUSTOMER));
			customerActors.add(new Actor(user.getId(), tokens.issue(user.getId(), UserRole.CUSTOMER)));
		}
		return new EvalActorsResponse(riderActors, restaurantActors, customerActors);
	}
}
