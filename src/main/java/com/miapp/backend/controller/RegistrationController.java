package com.miapp.backend.controller;

import com.miapp.backend.model.Registrations;
import com.miapp.backend.model.ExtraDataRequest;
import com.miapp.backend.model.RegistrationAttempts;
import com.miapp.backend.repository.RegistrationsRepository;
import com.miapp.backend.repository.RegistrationAttemptsRepository;
import com.miapp.backend.service.FaceService;
import com.miapp.backend.service.DniService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class RegistrationController {

    private final RegistrationsRepository registrationsRepo;
    private final RegistrationAttemptsRepository attemptsRepo;
    private final FaceService faceService;
    private final DniService dniService;

    // UMBRALES DE SEGURIDAD (IGUAL QUE ANTES)
    private static final double HARD_THRESHOLD = 0.72;
    private static final double SOFT_THRESHOLD = 0.60;

    // ============================================================
    //  ENTRYPOINT PRINCIPAL: AUTH
    // ============================================================
    @PostMapping("/auth")
    public ResponseEntity<?> authenticate(
            @RequestParam("dni") String dni,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "departamento", required = false) String departamento,
            @RequestParam(value = "provincia", required = false) String provincia,
            @RequestParam(value = "distrito", required = false) String distrito
    ) {
        Optional<Registrations> existingOpt = registrationsRepo.findByDni(dni);

        if (existingOpt.isEmpty()) {
            // Usuario primerizo
            return registerFlow(dni, file, departamento, provincia, distrito);
        } else {
            // Usuario existente, solo login facial
            return loginFlow(existingOpt.get(), file);
        }
    }

    // ============================================================
    //  REGISTRO (USUARIO NUEVO)
    // ============================================================
    private ResponseEntity<?> registerFlow(
            String dni,
            MultipartFile imageFile,
            String departamento,
            String provincia,
            String distrito
    ) {

        try {
            // 1) Consultar DNI externo
            Map<String, Object> dniResponse = dniService.getDniData(dni);
            boolean success = (dniResponse.get("success") instanceof Boolean b && b);

            if (!success) {
                return ResponseEntity.badRequest().body(Map.of(
                        "status", "error",
                        "message", "DNI no válido"
                ));
            }

            // 2) Datos devueltos por la API de DNI
            Map<String, Object> apiData = (Map<String, Object>) dniResponse.get("data");

            String fullName = String.valueOf(apiData.getOrDefault("nombre_completo", ""));
            String apiCity = String.valueOf(apiData.getOrDefault("departamento", ""));
            String apiProvince = String.valueOf(apiData.getOrDefault("provincia", ""));
            String apiDistrict = String.valueOf(apiData.getOrDefault("distrito", ""));

            // Datos ingresados manualmente desde el frontend
            String manualCity = departamento != null ? departamento.trim() : "";
            String manualProvince = provincia != null ? provincia.trim() : "";
            String manualDistrict = distrito != null ? distrito.trim() : "";

            // Preferimos lo manual si viene; si no, lo de la API
            String finalCity = !manualCity.isBlank() ? manualCity : apiCity;
            String finalProvince = !manualProvince.isBlank() ? manualProvince : apiProvince;
            String finalDistrict = !manualDistrict.isBlank() ? manualDistrict : apiDistrict;

            // 3) Extraer embedding facial
            float[] embedding = faceService.getEmbeddingFromPython(imageFile);

            // 4) Comparar con todos los usuarios actuales
            List<Registrations> all = registrationsRepo.findAll();
            FaceService.MatchResult match = faceService.findBestMatch(embedding, all);
            double sim = match.similarity();

            // 5) Registrar intento
            RegistrationAttempts attempt = new RegistrationAttempts();
            attempt.setDni(dni);
            attempt.setSimilarity((float) sim);
            attempt.setCreated_at(Instant.now());

            if (match.registration() != null) {
                attempt.setCandidate_registration_id(match.registration().getId());
            }

            // 🔴 FRAUDE: rostro ya registrado con OTRO DNI
            if (match.registration() != null &&
                    !match.registration().getDni().equals(dni) &&
                    sim > 0.60) {

                attempt.setVerdict("rejected");
                attempt.setReason("fraud_same_face_different_dni");
                attemptsRepo.save(attempt);

                return ResponseEntity.badRequest().body(Map.of(
                        "status", "error",
                        "message", "Este rostro ya está registrado con otro DNI"
                ));
            }

            // 🔴 FRAUDE DURO
            if (sim > HARD_THRESHOLD) {
                attempt.setVerdict("rejected");
                attempt.setReason("fraud");
                attemptsRepo.save(attempt);

                return ResponseEntity.badRequest().body(Map.of(
                        "status", "error",
                        "message", "Posible fraude facial"
                ));
            }

            // 🟡 Sospechoso
            if (sim >= SOFT_THRESHOLD) {
                attempt.setVerdict("flagged");
                attempt.setReason("suspect");
                attemptsRepo.save(attempt);

                return ResponseEntity.status(409).body(Map.of(
                        "status", "flagged",
                        "message", "Registro en revisión manual"
                ));
            }

            // 🟢 Registro válido
            attempt.setVerdict("accepted");
            attemptsRepo.save(attempt);

            Registrations reg = new Registrations();
            reg.setDni(dni);
            reg.setFull_name(fullName);
            reg.setCity(finalCity);
            reg.setProvince(finalProvince);
            reg.setDistrict(finalDistrict);
            reg.setStatus("registered");
            reg.setCreated_at(Instant.now());
            reg.setFace_embedding(faceService.embeddingToString(embedding));

            registrationsRepo.save(reg);

            return ResponseEntity.ok(Map.of(
                    "status", "registered",
                    "message", "Usuario registrado correctamente",
                    "dni", dni,
                    "nombre", fullName,
                    "departamento", finalCity,
                    "provincia", finalProvince,
                    "distrito", finalDistrict
            ));

        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.internalServerError().body(Map.of(
                    "status", "error",
                    "message", "Error en registro",
                    "detail", e.getMessage()
            ));
        }
    }

    // ============================================================
    //  LOGIN USUARIO EXISTENTE
    // ============================================================
    private ResponseEntity<?> loginFlow(Registrations reg, MultipartFile file) {

        try {
            float[] candidate = faceService.getEmbeddingFromPython(file);

            if (reg.getFace_embedding() == null) {
                return ResponseEntity.badRequest().body(Map.of(
                        "status", "error",
                        "message", "Usuario sin embedding registrado"
                ));
            }

            float[] stored = faceService.stringToEmbedding(reg.getFace_embedding());
            double similarity = faceService.cosineSimilarity(candidate, stored);

            if (similarity < 0.55) {
                return ResponseEntity.status(401).body(Map.of(
                        "status", "error",
                        "message", "La verificación facial falló",
                        "similarity", similarity
                ));
            }

            return ResponseEntity.ok(Map.of(
                    "status", "login_ok",
                    "message", "Login exitoso",
                    "user", reg.getFull_name(),
                    "similarity", similarity
            ));

        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of(
                    "status", "error",
                    "message", "Error en login",
                    "detail", e.getMessage()
            ));
        }
    }

    // ============================================================
    //  CONSULTA API DNI
    // ============================================================

    // ============================================================
    //  OPCIONAL: ENDPOINT PARA ACTUALIZAR DATOS EXTRA
    //  (ya no lo usamos en el flujo normal, pero lo dejamos por si acaso)
    // ============================================================
    @PostMapping("/save-extra-data")
    public ResponseEntity<?> saveExtraData(@RequestBody ExtraDataRequest req) {

        Optional<Registrations> optional = registrationsRepo.findByDni(req.getDni());

        if (optional.isEmpty()) {
            return ResponseEntity.badRequest().body(
                    Map.of(
                            "success", false,
                            "message", "El usuario aún no está registrado"
                    )
            );
        }

        Registrations reg = optional.get();
        reg.setCity(req.getDepartamento());
        reg.setProvince(req.getProvincia());
        reg.setDistrict(req.getDistrito());

        registrationsRepo.save(reg);

        return ResponseEntity.ok(
                Map.of("success", true)
        );
    }
}
