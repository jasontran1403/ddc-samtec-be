package com.ddc.reconcile.auth;

import com.ddc.reconcile.auth.repo.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/** Tra ten hien thi tu userId (fullName, fallback username). */
@Service
@RequiredArgsConstructor
public class UserLookup {

    private final UserRepository repo;

    private static String display(UserEntity u) {
        if (u == null) return null;
        return (u.getFullName() != null && !u.getFullName().isBlank()) ? u.getFullName() : u.getUsername();
    }

    @Transactional(readOnly = true)
    public String name(Long id) {
        if (id == null) return null;
        return repo.findById(id).map(UserLookup::display).orElse(null);
    }

    @Transactional(readOnly = true)
    public Map<Long, String> names(Collection<Long> ids) {
        Map<Long, String> m = new HashMap<>();
        for (UserEntity u : repo.findAllById(ids)) m.put(u.getId(), display(u));
        return m;
    }
}
