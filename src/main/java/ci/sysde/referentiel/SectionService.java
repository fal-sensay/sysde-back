package ci.sysde.referentiel;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import ci.sysde.common.BusinessException;
import ci.sysde.referentiel.ReferentielDtos.Group;
import ci.sysde.referentiel.ReferentielDtos.GroupInput;
import ci.sysde.referentiel.ReferentielDtos.Section;
import ci.sysde.referentiel.ReferentielDtos.SectionInput;
import ci.sysde.security.Acteur;
import ci.sysde.security.Perimetre;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sections et groupes de vulgarisation, gérés par le chef secteur (permission {@code GERER_SECTION}) sur les lots
 * de son secteur confiés à son opérateur. Lecture : selon le périmètre du compte.
 */
@Service
public class SectionService {

    /** Une ligne lue, avec le secteur du lot et son opérateur titulaire, avant le filtre de périmètre. */
    private record Candidat<T>(T valeur, UUID secteur, UUID operateur) {
    }

    /** Sous-requête : moniteur (compte MO actif, affectation en cours) de la section {@code s}. */
    private static final String MONITEUR_SQL = "(select f.compte_id from iam.affectation f join iam.compte c on c.id = f.compte_id where f.section_id = s.id and f.fin is null and f.supprime_le is null and c.profil = 'MO' and c.statut <> 'DESACTIVE' limit 1)";

    /** Moniteur de la section : compte MO actif ayant une affectation en cours sur elle. */
    private static final String MONITEUR_DE_SECTION = """
            select f.compte_id from iam.affectation f join iam.compte c on c.id = f.compte_id
             where f.section_id = :s and f.fin is null and f.supprime_le is null and c.profil = 'MO' and c.statut <> 'DESACTIVE'
             limit 1""";

    private final JdbcClient jdbc;
    private final AccesLot acces;
    private final SecteursVisibles visibles;

    SectionService(JdbcClient jdbc, AccesLot acces, SecteursVisibles visibles) {
        this.jdbc = jdbc;
        this.acces = acces;
        this.visibles = visibles;
    }

    // ------------------------------------------------------------------ sections

    @Transactional(readOnly = true)
    public List<Section> sections(Acteur acteur) {
        Perimetre p = acces.perimetre(acteur);
        Optional<Set<UUID>> secteurs = visibles.de(acteur);
        if (secteurs.isPresent() && secteurs.get().isEmpty()) {
            return List.of();
        }
        var requete = jdbc.sql("""
                select s.id, s.lot_id, s.nom, s.description, %s as moniteur_compte_id, l.secteur_id, %s as operateur_id
                  from referentiel.section s join referentiel.lot l on l.id = s.lot_id
                 where s.supprime_le is null and l.supprime_le is null %s
                 order by l.numero, s.numero""".formatted(MONITEUR_SQL, AccesLot.TITULAIRE, secteurs.isPresent() ? "and l.secteur_id in (:ids)" : ""));
        if (secteurs.isPresent()) {
            requete = requete.param("ids", secteurs.get());
        }
        Map<UUID, List<String>> villages = villagesParSection();
        return requete.query((rs, n) -> new Candidat<>(
                        new Section(rs.getObject("id", UUID.class), rs.getObject("lot_id", UUID.class), rs.getString("nom"),
                                rs.getString("description"), rs.getObject("moniteur_compte_id", UUID.class),
                                villages.getOrDefault(rs.getObject("id", UUID.class), List.of())),
                        rs.getObject("secteur_id", UUID.class), rs.getObject("operateur_id", UUID.class)))
                .list().stream()
                .filter(c -> voit(p, c.operateur(), c.secteur(), c.valeur().lotId(), c.valeur().id()))
                .map(Candidat::valeur)
                .toList();
    }

    @Transactional
    Section creerSection(Acteur acteur, SectionInput in) {
        AccesLot.Lot lot = acces.lot(in.lotId());
        acces.exigerEcriture(acteur, lot);
        String nom = normaliser(in.name());
        verifierNomSection(in.lotId(), nom, null);
        // Verrou sur le lot : deux créations simultanées n'obtiennent pas le même numéro.
        jdbc.sql("select id from referentiel.lot where id = :id for update").param("id", in.lotId()).query().singleValue();
        UUID id = jdbc.sql("""
                        insert into referentiel.section (lot_id, numero, nom, description)
                        values (:lot, (select coalesce(max(numero), 0) + 1 from referentiel.section
                                        where lot_id = :lot and supprime_le is null), :nom, :description)
                        returning id
                        """)
                .param("lot", in.lotId())
                .param("nom", nom)
                .param("description", in.description() == null ? "" : in.description().strip())
                .query(UUID.class)
                .single();
        if (in.villages() != null) {
            remplacerVillages(id, in.villages());
        }
        designerMoniteur(lot, id, null, in.monitorId());
        return lireSection(id);
    }

    /** Le lot d'une section ne change pas. */
    @Transactional
    Section modifierSection(Acteur acteur, UUID id, SectionInput in) {
        Section actuelle = lireSection(id);
        if (!actuelle.lotId().equals(in.lotId())) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Une section ne peut pas changer de lot.");
        }
        AccesLot.Lot lot = acces.lot(actuelle.lotId());
        acces.exigerEcriture(acteur, lot);
        String nom = normaliser(in.name());
        verifierNomSection(actuelle.lotId(), nom, id);
        jdbc.sql("update referentiel.section set nom = :nom, description = :description where id = :id")
                .param("id", id)
                .param("nom", nom)
                .param("description", in.description() == null ? "" : in.description().strip())
                .update();
        if (in.villages() != null) {
            remplacerVillages(id, in.villages());
        }
        designerMoniteur(lot, id, actuelle.monitorId(), in.monitorId());
        return lireSection(id);
    }

    private void verifierNomSection(UUID lot, String nom, UUID sauf) {
        boolean existe = jdbc.sql("""
                        select exists (select 1 from referentiel.section
                                        where lot_id = :lot and supprime_le is null and util.sans_accent(nom) = util.sans_accent(:nom)
                                          and (cast(:sauf as uuid) is null or id <> :sauf))
                        """)
                .param("lot", lot).param("nom", nom).param("sauf", sauf)
                .query(Boolean.class).single();
        if (existe) {
            throw new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES", "Une section porte déjà ce nom dans ce lot.");
        }
    }

    private Section lireSection(UUID id) {
        return jdbc.sql("select s.id, s.lot_id, s.nom, s.description, " + MONITEUR_SQL + " as moniteur_compte_id from referentiel.section s where s.id = :id and s.supprime_le is null")
                .param("id", id)
                .query((rs, n) -> new Section(rs.getObject("id", UUID.class), rs.getObject("lot_id", UUID.class),
                        rs.getString("nom"), rs.getString("description"), rs.getObject("moniteur_compte_id", UUID.class),
                        villagesDe(id)))
                .optional()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Section introuvable."));
    }

    // ------------------------------------------------------------------ villages et moniteur d'une section

    private Map<UUID, List<String>> villagesParSection() {
        Map<UUID, List<String>> parSection = new HashMap<>();
        jdbc.sql("select section_id, nom from referentiel.section_village order by util.sans_accent(nom)")
                .query((rs, n) -> Map.entry(rs.getObject("section_id", UUID.class), rs.getString("nom")))
                .list()
                .forEach(e -> parSection.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(e.getValue()));
        return parSection;
    }

    private List<String> villagesDe(UUID section) {
        return jdbc.sql("select nom from referentiel.section_village where section_id = :s order by util.sans_accent(nom)")
                .param("s", section).query(String.class).list();
    }

    /** Casse et accents ignorés : « Bahoua » et « bahoua » sont le même village. */
    static String cle(String texte) {
        return Normalizer.normalize(normaliser(texte), Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase();
    }

    /**
     * Remplace la liste des villages en bloc. Un village encore utilisé (par un groupe de la section ou par une plantation
     * qui lui est affectée) ne peut pas être retiré.
     */
    private void remplacerVillages(UUID section, List<String> demandes) {
        Map<String, String> voulus = new LinkedHashMap<>();
        for (String v : demandes) {
            if (v != null && !v.isBlank()) {
                voulus.putIfAbsent(cle(v), normaliser(v));
            }
        }
        Map<String, UUID> actuels = new LinkedHashMap<>();
        jdbc.sql("select id, nom from referentiel.section_village where section_id = :s")
                .param("s", section)
                .query((rs, n) -> Map.entry(cle(rs.getString("nom")), rs.getObject("id", UUID.class)))
                .list().forEach(e -> actuels.put(e.getKey(), e.getValue()));
        for (var e : actuels.entrySet()) {
            if (voulus.containsKey(e.getKey())) {
                continue;
            }
            String nom = jdbc.sql("select nom from referentiel.section_village where id = :id").param("id", e.getValue())
                    .query(String.class).single();
            if (villageUtilise(section, nom)) {
                throw new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES",
                        "Le village « " + nom + " » est encore utilisé par un groupe ou par des plantations de cette section.");
            }
            jdbc.sql("delete from referentiel.section_village where id = :id").param("id", e.getValue()).update();
        }
        for (var e : voulus.entrySet()) {
            if (!actuels.containsKey(e.getKey())) {
                jdbc.sql("insert into referentiel.section_village (section_id, nom) values (:s, :nom)")
                        .param("s", section).param("nom", e.getValue()).update();
            }
        }
    }

    private boolean villageUtilise(UUID section, String nom) {
        return jdbc.sql("""
                        select exists (select 1 from planning.groupe_vulgarisation
                                        where section_id = :s and supprime_le is null
                                          and util.sans_accent(village) = util.sans_accent(:nom))
                            or exists (select 1 from plantation.plantation
                                        where section_id = :s and supprime_le is null
                                          and util.sans_accent(village) = util.sans_accent(:nom))
                        """)
                .param("s", section).param("nom", nom).query(Boolean.class).single();
    }

    /**
     * Désigne le moniteur de la section : l'affectation MO en cours est close et une nouvelle est ouverte sur la section
     * (la base refuse un second moniteur, un lot non attribué à l'opérateur ou un autre secteur). Sans moniteur demandé
     * ({@code demande} nul) ou identique à l'actuel, rien ne change. Les groupes de la section suivent le nouveau moniteur.
     */
    private void designerMoniteur(AccesLot.Lot lot, UUID section, UUID actuel, UUID demande) {
        if (demande == null || demande.equals(actuel)) {
            return;
        }
        verifierMoniteur(lot, demande);
        jdbc.sql("""
                        select sec.nom from iam.affectation f join referentiel.section sec on sec.id = f.section_id
                         where f.compte_id = :c and f.section_id <> :s and f.fin is null and f.supprime_le is null
                         limit 1
                        """)
                .param("c", demande).param("s", section).query(String.class).optional().ifPresent(autre -> {
                    throw new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES",
                            "Ce moniteur est déjà responsable de la section « " + autre + " » : un moniteur n'a qu'une section.");
                });
        jdbc.sql("""
                        update iam.affectation set fin = greatest(current_date, debut)
                         where section_id = :s and fin is null and supprime_le is null
                           and compte_id in (select id from iam.compte where profil = 'MO')
                        """)
                .param("s", section).update();
        jdbc.sql("""
                        insert into iam.affectation (compte_id, operateur_id, secteur_id, lot_id, section_id)
                        values (:c, :o, :secteur, :lot, :s)
                        """)
                .param("c", demande).param("o", lot.operateurId()).param("secteur", lot.secteurId())
                .param("lot", lot.id()).param("s", section).update();
        jdbc.sql("update planning.groupe_vulgarisation set moniteur_compte_id = :m where section_id = :s and supprime_le is null")
                .param("m", demande).param("s", section).update();
    }

    /**
     * Moniteur facultatif ; s'il est donné : compte MO actif de l'opérateur du lot, libre (aucune affectation en cours)
     * ou déjà affecté dans le secteur du lot. Un moniteur n'a qu'une section (règle du profil MO) : le choix d'un moniteur
     * déjà responsable d'une autre section est refusé par {@link #designerMoniteur}.
     */
    private void verifierMoniteur(AccesLot.Lot lot, UUID moniteur) {
        if (moniteur == null) {
            return;
        }
        if (lot.operateurId() == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Ce lot n'est confié à aucun opérateur.");
        }
        boolean valide = jdbc.sql("""
                        select exists (
                          select 1 from iam.compte c
                           where c.id = :m and c.profil = 'MO' and c.statut <> 'DESACTIVE' and c.supprime_le is null
                             and c.operateur_id = :operateur
                             and not exists (select 1 from iam.affectation f
                                              where f.compte_id = c.id and f.secteur_id <> :secteur
                                                and f.fin is null and f.supprime_le is null))
                        """)
                .param("m", moniteur).param("operateur", lot.operateurId()).param("secteur", lot.secteurId())
                .query(Boolean.class).single();
        if (!valide) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                    "Le moniteur doit être un compte MO actif de cet opérateur, libre ou affecté à ce secteur.");
        }
    }

    // ------------------------------------------------------------------ groupes

    @Transactional(readOnly = true)
    public List<Group> groupes(Acteur acteur) {
        Perimetre p = acces.perimetre(acteur);
        Optional<Set<UUID>> secteurs = visibles.de(acteur);
        if (secteurs.isPresent() && secteurs.get().isEmpty()) {
            return List.of();
        }
        var requete = jdbc.sql("""
                select g.id, g.lot_id, g.section_id, g.nom, g.village, g.delegue, g.moniteur_compte_id, l.secteur_id,
                       %s as operateur_id
                  from planning.groupe_vulgarisation g join referentiel.lot l on l.id = g.lot_id
                 where g.supprime_le is null %s
                 order by l.numero, g.nom""".formatted(AccesLot.TITULAIRE, secteurs.isPresent() ? "and l.secteur_id in (:ids)" : ""));
        if (secteurs.isPresent()) {
            requete = requete.param("ids", secteurs.get());
        }
        return requete.query((rs, n) -> new Candidat<>(ligneGroupe(rs), rs.getObject("secteur_id", UUID.class),
                        rs.getObject("operateur_id", UUID.class)))
                .list().stream()
                .filter(c -> voit(p, c.operateur(), c.secteur(), c.valeur().lotId(), c.valeur().sectionId()))
                .map(Candidat::valeur)
                .toList();
    }

    @Transactional
    Group creerGroupe(Acteur acteur, GroupInput in) {
        AccesLot.Lot lot = acces.lot(in.lotId());
        acces.exigerEcriture(acteur, lot);
        UUID moniteur = verifierGroupe(lot, in, null);
        UUID id = jdbc.sql("""
                        insert into planning.groupe_vulgarisation (lot_id, section_id, nom, village, delegue, moniteur_compte_id)
                        values (:lot, :section, :nom, :village, :delegue, :moniteur)
                        returning id
                        """)
                .param("lot", in.lotId())
                .param("section", in.sectionId())
                .param("nom", normaliser(in.name()))
                .param("village", vide(in.village()))
                .param("delegue", vide(in.delegate()))
                .param("moniteur", moniteur)
                .query(UUID.class)
                .single();
        return lireGroupe(id);
    }

    /** Le lot et la section d'un groupe ne changent pas. */
    @Transactional
    Group modifierGroupe(Acteur acteur, UUID id, GroupInput in) {
        Group actuel = lireGroupe(id);
        if (!actuel.lotId().equals(in.lotId()) || !actuel.sectionId().equals(in.sectionId())) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                    "Le lot et la section d'un groupe ne changent pas.");
        }
        AccesLot.Lot lot = acces.lot(actuel.lotId());
        acces.exigerEcriture(acteur, lot);
        UUID moniteur = verifierGroupe(lot, in, id);
        jdbc.sql("""
                        update planning.groupe_vulgarisation
                           set nom = :nom, village = :village, delegue = :delegue, moniteur_compte_id = :moniteur
                         where id = :id
                        """)
                .param("id", id)
                .param("nom", normaliser(in.name()))
                .param("village", vide(in.village()))
                .param("delegue", vide(in.delegate()))
                .param("moniteur", moniteur)
                .update();
        return lireGroupe(id);
    }

    /**
     * Section du lot, nom libre dans la section, village parmi ceux de la section, moniteur MO actif du même opérateur et
     * du même secteur. Le moniteur du groupe est celui de sa section (à défaut, celui demandé) ; il est renvoyé.
     */
    private UUID verifierGroupe(AccesLot.Lot lot, GroupInput in, UUID sauf) {
        boolean sectionDuLot = jdbc.sql("select exists (select 1 from referentiel.section where id = :s and lot_id = :l and supprime_le is null)")
                .param("s", in.sectionId()).param("l", in.lotId()).query(Boolean.class).single();
        if (!sectionDuLot) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Cette section n'appartient pas à ce lot.");
        }
        if (lot.operateurId() == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE", "Ce lot n'est confié à aucun opérateur.");
        }
        boolean nomPris = jdbc.sql("""
                        select exists (select 1 from planning.groupe_vulgarisation
                                        where section_id = :s and supprime_le is null
                                          and util.sans_accent(nom) = util.sans_accent(:nom)
                                          and (cast(:sauf as uuid) is null or id <> :sauf))
                        """)
                .param("s", in.sectionId()).param("nom", normaliser(in.name())).param("sauf", sauf)
                .query(Boolean.class).single();
        if (nomPris) {
            throw new BusinessException(HttpStatus.CONFLICT, "CONFLIT_DONNEES", "Un groupe porte déjà ce nom dans cette section.");
        }
        String village = vide(in.village());
        if (village != null && villagesDe(in.sectionId()).stream().noneMatch(v -> cle(v).equals(cle(village)))) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                    "Le village « " + village + " » n'est pas un village de cette section : ajoutez-le d'abord à la section.");
        }
        UUID moniteur = jdbc.sql(MONITEUR_DE_SECTION)
                .param("s", in.sectionId()).query(UUID.class).optional().orElse(in.monitorId());
        if (in.monitorId() != null && moniteur != null && !moniteur.equals(in.monitorId())) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                    "Le moniteur d'un groupe est celui de sa section : changez le moniteur de la section.");
        }
        if (moniteur == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "REQUETE_INVALIDE",
                    "Cette section n'a pas de moniteur : désignez-en un sur la section avant d'y créer un groupe.");
        }
        verifierMoniteur(lot, moniteur);
        return moniteur;
    }

    private Group lireGroupe(UUID id) {
        return jdbc.sql("""
                        select id, lot_id, section_id, nom, village, delegue, moniteur_compte_id
                          from planning.groupe_vulgarisation where id = :id and supprime_le is null
                        """)
                .param("id", id)
                .query((rs, n) -> ligneGroupe(rs))
                .optional()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "INTROUVABLE", "Groupe introuvable."));
    }

    private static Group ligneGroupe(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Group(rs.getObject("id", UUID.class), rs.getObject("lot_id", UUID.class),
                rs.getObject("section_id", UUID.class), rs.getString("nom"),
                rs.getString("village") == null ? "" : rs.getString("village"),
                rs.getString("delegue") == null ? "" : rs.getString("delegue"),
                rs.getObject("moniteur_compte_id", UUID.class));
    }

    // ------------------------------------------------------------------ utilitaires

    /** Visibilité d'une section ou d'un groupe : l'opérateur titulaire du lot doit être visible du compte. */
    private static boolean voit(Perimetre p, UUID operateurDuLot, UUID secteur, UUID lot, UUID section) {
        if (p.estNational()) {
            return true;
        }
        return operateurDuLot != null && p.voitSection(operateurDuLot, secteur, lot, section);
    }

    /** Espaces de bord retirés, espaces multiples réduits : l'unicité ne tient pas compte des espaces en trop. */
    static String normaliser(String nom) {
        return nom.strip().replaceAll("\\s+", " ");
    }

    private static String vide(String texte) {
        return texte == null || texte.isBlank() ? null : texte.strip();
    }
}
