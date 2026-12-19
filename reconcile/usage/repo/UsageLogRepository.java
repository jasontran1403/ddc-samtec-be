package com.ddc.reconcile.usage.repo;

import com.ddc.reconcile.usage.UsageLogEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface UsageLogRepository extends JpaRepository<UsageLogEntity, Long> {
    List<UsageLogEntity> findTop100ByUserIdOrderByCreatedAtDesc(Long userId);

    List<UsageLogEntity> findByUserId(Long userId);

    List<UsageLogEntity> findAllByOrderByCreatedAtDesc();

    @Query("select coalesce(sum(u.inputTokens),0) from UsageLogEntity u where u.userId = :uid")
    long sumInput(@Param("uid") Long uid);

    @Query("select coalesce(sum(u.outputTokens),0) from UsageLogEntity u where u.userId = :uid")
    long sumOutput(@Param("uid") Long uid);

    @Query("select coalesce(sum(u.inputTokens),0) from UsageLogEntity u")
    long sumAllInput();

    @Query("select coalesce(sum(u.outputTokens),0) from UsageLogEntity u")
    long sumAllOutput();

    // ---- theo loai goi (de tinh chi phi batch giam gia) ----
    @Query("select coalesce(sum(u.inputTokens),0) from UsageLogEntity u where u.userId = :uid and u.callType = :ct")
    long sumInputByType(@Param("uid") Long uid, @Param("ct") String ct);

    @Query("select coalesce(sum(u.outputTokens),0) from UsageLogEntity u where u.userId = :uid and u.callType = :ct")
    long sumOutputByType(@Param("uid") Long uid, @Param("ct") String ct);

    @Query("select coalesce(sum(u.inputTokens),0) from UsageLogEntity u where u.callType = :ct")
    long sumAllInputByType(@Param("ct") String ct);

    @Query("select coalesce(sum(u.outputTokens),0) from UsageLogEntity u where u.callType = :ct")
    long sumAllOutputByType(@Param("ct") String ct);
}