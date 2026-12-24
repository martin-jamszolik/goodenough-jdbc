@SuppressWarnings({"requires-automatic", "requires-transitive-automatic"})
module org.viablespark.persistence {
  exports org.viablespark.persistence;
  exports org.viablespark.persistence.dsl;
  exports org.viablespark.persistence.jackson;
  exports org.viablespark.persistence.validation;

  requires transitive spring.jdbc;
  requires spring.core;
  requires spring.beans;
  requires spring.tx;
  requires transitive java.sql;
  requires org.slf4j;
  requires static com.fasterxml.jackson.annotation;
}
