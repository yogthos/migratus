CREATE TABLE note(body text); -- Thing
--;;
INSERT INTO note VALUES ('5--10'); /* Thing */
--;;
CREATE FUNCTION first_note() RETURNS text AS $$
BEGIN
  -- it's kept in the function's source
  RETURN (SELECT body || '--' FROM note);
END;
$$ LANGUAGE plpgsql; -- Thing; other thing
