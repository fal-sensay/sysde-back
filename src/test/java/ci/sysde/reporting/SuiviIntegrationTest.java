package ci.sysde.reporting;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import ci.sysde.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Suivi des réalisations : états, preuves, planning rouvert, activité spontanée, périmètres, noms des participants. */
class SuiviIntegrationTest extends AbstractIntegrationTest {

    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, 4};

    private Map<String, Object> envoyer(RestClient c, UUID id, Map<String, Object> corps) {
        var r = c.put().uri("/realisations/" + id).contentType(MediaType.APPLICATION_JSON).body(corps).retrieve().toEntity(OBJET);
        assertThat(statut(r)).as("envoi " + r.getBody()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private Map<String, Object> terminee(LocalDate jour) {
        OffsetDateTime debut = jour.atTime(8, 0).atOffset(ZoneOffset.UTC);
        var m = new HashMap<String, Object>();
        m.put("status", "TERMINEE");
        m.put("startedAt", debut.toString());
        m.put("endedAt", debut.plusHours(1).toString());
        return m;
    }

    private Map<String, Object> lire(RestClient c, String chemin) {
        var r = c.get().uri(chemin).retrieve().toEntity(OBJET);
        assertThat(statut(r)).as("GET " + chemin).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> activites(Map<String, Object> suivi) {
        return (List<Map<String, Object>>) suivi.get("activities");
    }

    private HttpStatus statutDe(RestClient c, String chemin) {
        return statut(c.get().uri(chemin).retrieve().toEntity(String.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void unTechnicienConstateSesActivitesAvecLeursPreuvesMemeApresReouvertureDuPlanning() {
        Secteur s = secteur("SV", "04");
        var mo = s.moC();
        String suiviDuMo = "/realisations/suivi?annee=" + ANNEE;
        var lignes = List.of(ligne("VISITE_PLANTATION", 1, 1, s, true, "SV-1"), ligne("VISITE_PLANTATION", 1, 2, s, true, "SV-2"),
                ligne("VISITE_PLANTATION", 12, 31, s, true, "SV-3"));
        var plan = put(mo, "/plannings/mon-planning/lignes", lignes).getBody();
        // rien de validé : rien à suivre
        assertThat(activites(lire(mo, suiviDuMo))).isEmpty();
        post(mo, "/plannings/mon-planning/soumission");
        s.cs().post().uri("/plannings/" + plan.get("id") + "/validation").contentType(MediaType.APPLICATION_JSON).body(Map.of())
                .retrieve().toBodilessEntity();

        var enregistrees = (List<Map<String, Object>>) plan.get("lines");
        UUID participant = UUID.randomUUID();
        assertThat(statut(mo.post().uri("/participants").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("id", participant.toString(), "lastName", "Kone", "firstName", "Awa", "village", "Ayame"))
                .retrieve().toEntity(OBJET))).isIn(HttpStatus.OK, HttpStatus.CREATED);
        UUID realisation = UUID.randomUUID();
        var corps = terminee(LocalDate.of(ANNEE, 1, 1));
        corps.put("lineId", enregistrees.get(0).get("id"));
        corps.put("observations", "Parcelle propre");
        corps.put("attendance", List.of(Map.of("participantId", participant.toString(), "day", LocalDate.of(ANNEE, 1, 1).toString(), "present", true)));
        envoyer(mo, realisation, corps);
        assertThat(statut(mo.put().uri("/realisations/" + realisation + "/photos/" + UUID.randomUUID()).contentType(MediaType.IMAGE_JPEG)
                .body(JPEG).retrieve().toEntity(OBJET))).isEqualTo(HttpStatus.OK);

        var suivi = lire(mo, suiviDuMo);
        assertThat((Map<String, Object>) suivi.get("account")).containsEntry("accountId", s.mo().toString()).containsEntry("profile", "MO");
        var a = activites(suivi);
        assertThat(a).extracting(x -> x.get("state")).containsExactly("REALISEE", "EN_RETARD", "A_VENIR");
        // réalisée sans position : anomalie, avec ses preuves
        assertThat(a.get(0)).containsEntry("realisationId", realisation.toString()).containsEntry("anomaly", "SANS_GEO")
                .containsEntry("hasPosition", false).containsEntry("photoCount", 1).containsEntry("presentCount", 1)
                .containsEntry("plantationName", "SV-1").containsEntry("spontaneous", false);
        assertThat(a.get(1)).doesNotContainKeys("realisationId", "anomaly", "doneOn");
        assertThat((List<Map<String, Object>>) lire(mo, "/realisations/" + realisation).get("people"))
                .singleElement().satisfies(p -> assertThat(p).containsEntry("lastName", "Kone").containsEntry("village", "Ayame"));

        // planning rouvert : seule la ligne déjà réalisée reste à constater
        assertThat(statut(post(mo, "/plannings/mon-planning/reouverture"))).isEqualTo(HttpStatus.OK);
        assertThat(activites(lire(mo, suiviDuMo))).singleElement()
                .satisfies(x -> assertThat(x).containsEntry("realisationId", realisation.toString()));
    }

    @Test
    void uneActiviteSpontaneeEstSuivieSansDatePrevue() {
        Secteur s = secteur("SV", "04");
        var corps = terminee(LocalDate.of(ANNEE, 1, 3));
        corps.put("activityId", activite("DECOUVERTE_VERGER").toString());
        corps.put("plantationRef", plantation(s, "SV-4"));
        corps.put("latitude", 5.345678);
        corps.put("longitude", -4.012345);
        UUID id = UUID.randomUUID();
        envoyer(s.moC(), id, corps);

        assertThat(activites(lire(s.moC(), "/realisations/suivi?annee=" + ANNEE))).singleElement()
                .satisfies(x -> assertThat(x).containsEntry("spontaneous", true).containsEntry("state", "REALISEE")
                        .containsEntry("plantationName", "SV-4").containsEntry("hasPosition", true)
                        .containsEntry("doneOn", LocalDate.of(ANNEE, 1, 3).toString()).doesNotContainKeys("lineId", "plannedOn"));
    }

    @Test
    void chacunLesSiennesLeChefSecteurEtLaSecretaireCellesDeLEquipe() {
        Secteur s = secteur("SV", "04");
        Secteur autre = secteur("SW", "02");
        var coC = clientCompte(s.co(), "CO", s.equipe().operateur());
        String duMo = "/realisations/suivi?annee=" + ANNEE + "&accountId=" + s.mo();

        assertThat(statutDe(s.moC(), duMo)).isEqualTo(HttpStatus.OK);
        // le contrôleur ordinaire de la même section suit son moniteur ; celui d'un autre secteur ne le voit pas
        assertThat(statutDe(coC, duMo)).isEqualTo(HttpStatus.OK);
        assertThat(statutDe(clientCompte(autre.co(), "CO", autre.equipe().operateur()), duMo)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statutDe(s.cs(), duMo)).isEqualTo(HttpStatus.OK);
        assertThat(statutDe(s.seC(), duMo)).isEqualTo(HttpStatus.OK);
        assertThat(statutDe(autre.cs(), duMo)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statutDe(s.moC(), "/realisations/suivi/equipe")).isEqualTo(HttpStatus.FORBIDDEN);

        // la secrétaire consulte le chef secteur, qui se voit lui-même en tête de son équipe
        assertThat(statutDe(s.seC(), "/realisations/suivi?accountId=" + s.equipe().cs())).isEqualTo(HttpStatus.OK);
        var duCs = s.cs().get().uri("/realisations/suivi/equipe?annee=" + ANNEE).retrieve().toEntity(LISTE).getBody();
        assertThat(duCs.get(0)).containsEntry("accountId", s.equipe().cs().toString()).containsEntry("self", true);
        assertThat(duCs).extracting(x -> x.get("accountId")).contains(s.mo().toString(), s.co().toString())
                .doesNotContain(s.se().toString(), autre.mo().toString());
        var deLaSecretaire = s.seC().get().uri("/realisations/suivi/equipe?annee=" + ANNEE).retrieve().toEntity(LISTE).getBody();
        assertThat(deLaSecretaire).extracting(x -> x.get("accountId")).contains(s.equipe().cs().toString(), s.mo().toString());
        assertThat(deLaSecretaire).allSatisfy(x -> assertThat(x).containsEntry("self", false));
        assertThat(statutDe(s.cs(), "/realisations/suivi?annee=1800")).isEqualTo(HttpStatus.BAD_REQUEST);

        // le contrôleur de saignée suit les CF et FS de ses lots, lui en tête, avec le numéro de leurs lots
        var lot0 = s.equipe().lots().get(0);
        var lot1 = s.equipe().lots().get(1);
        var op = s.equipe().operateur();
        var cf = creerCompte(s.equipe().cs(), op, "CF");
        var fsMemeLot = creerCompte(s.equipe().cs(), op, "FS");
        var fsAutreLot = creerCompte(s.equipe().cs(), op, "FS");
        affecter(cf, op, s.equipe().secteur(), lot0, null);
        affecter(fsMemeLot, op, s.equipe().secteur(), lot0, null);
        affecter(fsAutreLot, op, s.equipe().secteur(), lot1, null);
        var cfC = clientCompte(cf, "CF", op);
        var duCf = cfC.get().uri("/realisations/suivi/equipe?annee=" + ANNEE).retrieve().toEntity(LISTE).getBody();
        assertThat(duCf.get(0)).containsEntry("accountId", cf.toString()).containsEntry("self", true);
        assertThat(duCf).extracting(x -> x.get("accountId")).containsExactlyInAnyOrder(cf.toString(), fsMemeLot.toString());
        assertThat(duCf.get(1).get("lots")).isEqualTo(List.of(numeroDeLot(lot0)));
        assertThat(statutDe(cfC, "/realisations/suivi?annee=" + ANNEE + "&accountId=" + fsMemeLot)).isEqualTo(HttpStatus.OK);
        assertThat(statutDe(cfC, "/realisations/suivi?annee=" + ANNEE + "&accountId=" + fsAutreLot)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statutDe(cfC, "/realisations/suivi?annee=" + ANNEE + "&accountId=" + s.mo())).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void leControleurOrdinaireSuitLesCoEtMoDeSesSections() {
        Secteur s = secteur("SO", "05");
        var eq = s.equipe();
        var op = eq.operateur();
        var autreSection = sectionDe(eq, "Sud-" + UUID.randomUUID().toString().substring(0, 8));
        var moAutre = creerCompte(eq.cs(), op, "MO");
        affecter(moAutre, op, eq.secteur(), eq.lots().get(0), autreSection);
        var coC = clientCompte(s.co(), "CO", op);
        var equipe = coC.get().uri("/realisations/suivi/equipe?annee=" + ANNEE).retrieve().toEntity(LISTE).getBody();
        assertThat(equipe.get(0)).containsEntry("accountId", s.co().toString()).containsEntry("self", true);
        assertThat(equipe).extracting(x -> x.get("accountId")).containsExactlyInAnyOrder(s.co().toString(), s.mo().toString());
        assertThat(statutDe(coC, "/realisations/suivi?annee=" + ANNEE + "&accountId=" + s.mo())).isEqualTo(HttpStatus.OK);
        assertThat(statutDe(coC, "/realisations/suivi?annee=" + ANNEE + "&accountId=" + moAutre)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private int numeroDeLot(java.util.UUID lot) {
        return jdbc.sql("select numero from referentiel.lot where id = :id").param("id", lot).query(Integer.class).single();
    }
}
