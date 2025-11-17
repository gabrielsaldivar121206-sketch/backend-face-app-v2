package com.miapp.backend.model;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

@Data
@Entity
@Table(name = "registrations", schema = "public")
public class Registrations {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(unique = true, nullable = false)
    private String dni;

    private String full_name;
    private String city;
    private String province;
    private String district;

    private String photo_path;
    private String status;
    private String reason;

    private Instant created_at;

    // Embedding almacenado como JSON en TEXT
    @Column(name = "face_embedding", columnDefinition = "TEXT")
    private String face_embedding;
}

