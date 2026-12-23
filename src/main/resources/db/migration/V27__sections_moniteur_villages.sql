-- ============================================================================
-- V27 — Sections : villages
-- ============================================================================
-- Une section est l'espace de travail d'un moniteur : son moniteur est celui de l'affectation MO de la section
-- (iam.affectation, un seul moniteur par section : règle déjà garantie par iam.verifier_affectation). Il n'est donc pas
-- recopié ici. La section porte en revanche la liste de ses villages ; un groupe de vulgarisation choisit son village
-- parmi eux.
-- Suppression réelle (un village retiré n'a pas d'historique) ; nom unique dans la section, casse et accents ignorés.
CREATE TABLE referentiel.section_village (
    id          uuid        PRIMARY KEY DEFAULT util.uuid_v7(),
    section_id  uuid        NOT NULL REFERENCES referentiel.section (id),
    nom         varchar(80) NOT NULL CHECK (length(btrim(nom)) > 0),
    cree_le     timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_section_village_nom ON referentiel.section_village (section_id, util.sans_accent(nom));
GRANT DELETE ON referentiel.section_village TO sysde_app;

-- Reprise : les villages déjà saisis sur les groupes deviennent des villages de leur section.
INSERT INTO referentiel.section_village (section_id, nom)
SELECT DISTINCT ON (g.section_id, util.sans_accent(g.village)) g.section_id, btrim(g.village)
  FROM planning.groupe_vulgarisation g
 WHERE g.supprime_le IS NULL AND g.village IS NOT NULL AND length(btrim(g.village)) > 0;
