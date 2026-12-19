-- Do not infer markers for preexisting deletion orders.
CREATE TABLE root_only_deletion_marker (
  object_type text NOT NULL CHECK (object_type IN ('profile', 'team', 'project', 'file')),
  object_id uuid NOT NULL,
  marker_id uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE,
  PRIMARY KEY (object_type, object_id)
);
