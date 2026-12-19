package com.ddc.reconcile.usage.repo;

import com.ddc.reconcile.usage.FundEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface FundRepository extends JpaRepository<FundEntity, Long> {
    List<FundEntity> findTop100ByUserIdOrderByCreatedAtDesc(Long userId);

    // Pool chung (tat ca cac khoan nap)
    List<FundEntity> findTop100ByOrderByCreatedAtDesc();

    @Query("select coalesce(sum(f.amount),0) from FundEntity f")
    double sumAll();
}
