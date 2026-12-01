package com.example.capstone.global.feature.repository;

import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import com.example.capstone.global.feature.domain.FeatureFlag;

public interface FeatureFlagRepository extends JpaRepository<FeatureFlag, String> {
    @Query("select f.enabled from FeatureFlag f where f.key = :key")
    Optional<Boolean> enabled(String key);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from FeatureFlag f where f.key = :key")
    Optional<FeatureFlag> lockByKey(String key);

    List<FeatureFlag> findAllByOrderByKeyAsc();
}
