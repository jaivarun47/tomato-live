package com.tomato.live.actor;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

@Entity
@Table(name = "actors")
public class Actor {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ActorRole role;

    private Integer capacity;
    private Double latitude;
    private Double longitude;

    protected Actor() {
    }

    private Actor(ActorRole role, Integer capacity, Double latitude, Double longitude) {
        this.role = role;
        this.capacity = capacity;
        this.latitude = latitude;
        this.longitude = longitude;
    }

    public static Actor rider(int capacity, double latitude, double longitude) {
        return new Actor(ActorRole.RIDER, capacity, latitude, longitude);
    }

    public static Actor restaurant(double latitude, double longitude) {
        return new Actor(ActorRole.RESTAURANT, null, latitude, longitude);
    }

    public static Actor customer() {
        return new Actor(ActorRole.CUSTOMER, null, null, null);
    }

    public static Actor admin() {
        return new Actor(ActorRole.ADMIN, null, null, null);
    }

    public UUID getId() {
        return id;
    }

    public ActorRole getRole() {
        return role;
    }

    public Integer getCapacity() {
        return capacity;
    }
}
