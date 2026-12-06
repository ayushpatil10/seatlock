package com.seatlock.backend.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "bookings")
public class Booking {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;

    private Integer seatId;

    private Integer eventId;

    private String status;

    private LocalDateTime createdAt;

    @Column(unique = true)
    private String idempotencyKey;

    @JsonIgnore
    private String lockToken;

    public Booking() {
    }

    public Booking(Integer id, Integer seatId, Integer eventId,
                   String status, LocalDateTime createdAt, String idempotencyKey) {
        this.id = id;
        this.seatId = seatId;
        this.eventId = eventId;
        this.status = status;
        this.createdAt = createdAt;
        this.idempotencyKey = idempotencyKey;
    }

    public Integer getId() {
        return id;
    }

    public Integer getSeatId() {
        return seatId;
    }

    public Integer getEventId() {
        return eventId;
    }

    public String getStatus() {
        return status;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setSeatId(Integer seatId) {
        this.seatId = seatId;
    }

    public void setEventId(Integer eventId) {
        this.eventId = eventId;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getLockToken() {
        return lockToken;
    }

    public void setLockToken(String lockToken) {
        this.lockToken = lockToken;
    }

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
