package no.nav.dokdistfordeling.dokdistdb.repository;

import jakarta.persistence.EntityManager;

/// Kopiert og modifisiert fra HibernateRepositoryImpl.java i [hypersistence-utils-hibernate-71](https://github.com/vladmihalcea/hypersistence-utils)
///
/// @param <T> JPA entiteten.
public class HibernateRepositoryImpl<T> implements HibernateRepository<T> {

	private final EntityManager entityManager;

	public HibernateRepositoryImpl(EntityManager entityManager) {
		this.entityManager = entityManager;
	}

	public <S extends T> S persist(S entity) {
		entityManager.persist(entity);
		return entity;
	}

}