/**********************************************************************
 *
 * Copyright (c) 2004 Olaf Willuhn
 * All rights reserved.
 * 
 * This software is copyrighted work licensed under the terms of the
 * Jameica License.  Please consult the file "LICENSE" for details. 
 *
 **********************************************************************/

package de.willuhn.jameica.hbci.synchronize.hbci;

import java.rmi.RemoteException;
import java.util.ArrayList;
import java.util.List;

import de.willuhn.jameica.hbci.SynchronizeOptions;
import de.willuhn.jameica.hbci.rmi.Konto;
import de.willuhn.jameica.hbci.rmi.KontoType;
import de.willuhn.jameica.hbci.server.BPDUtil;
import de.willuhn.jameica.hbci.server.BPDUtil.Query;
import de.willuhn.jameica.hbci.server.BPDUtil.Support;
import de.willuhn.jameica.hbci.server.hbci.AbstractHBCIJob;
import de.willuhn.jameica.hbci.server.hbci.HBCIKreditkartenUmsatzJob;
import de.willuhn.jameica.hbci.server.hbci.HBCISaldoJob;
import de.willuhn.jameica.hbci.server.hbci.HBCIUmsatzJob;
import de.willuhn.jameica.hbci.synchronize.jobs.SynchronizeJobKontoauszug;
import de.willuhn.logging.Logger;
import de.willuhn.util.ApplicationException;
import de.willuhn.util.TypedProperties;

/**
 * Ein Synchronize-Job fuer das Abrufen der Umsaetze und des Saldos eines Kontos.
 */
public class HBCISynchronizeJobKontoauszug extends SynchronizeJobKontoauszug implements HBCISynchronizeJob
{
  /**
   * Die Segment-Version von HKSAL, ab der HBCI4Java IBAN und BIC des Kontos verlangt.
   */
  private final static int SALDO_VERSION_SEPA = 7;

  @Override
  public AbstractHBCIJob[] createHBCIJobs() throws RemoteException, ApplicationException
  {
    // BUGZILLA 346: Das bleibt weiterhin
    // ein Sync-Job, der aber je nach Konfiguration ggf.
    // nur Saldo oder nur Umsaetze abruft
    Konto k              = (Konto) this.getContext(CTX_ENTITY);
    Boolean forceSaldo   = (Boolean) this.getContext(CTX_FORCE_SALDO);
    Boolean forceUmsatz  = (Boolean) this.getContext(CTX_FORCE_UMSATZ);
    
    SynchronizeOptions o = new SynchronizeOptions(k);
    
    // Nur bei Kreditkartenkonten gesetzt, deren Bank den Umsatzabruf per DKKKU anbietet
    Support support = getDkkkuSupport(k);

    List<AbstractHBCIJob> jobs = new ArrayList<AbstractHBCIJob>();
    if (o.getSyncSaldo() || (forceSaldo != null && forceSaldo.booleanValue()))
    {
      // Kreditkartenkonten besitzen i.d.R. weder IBAN noch BIC. Erlaubt die Bank den
      // regulaeren Saldo-Abruf (HKSAL) fuer das Konto nicht oder laesst er sich mangels
      // IBAN/BIC gar nicht erzeugen, dann scheitert der Auftrag bereits lokal in
      // HBCI4Java ("property my.bic is not set") und reisst die restlichen Auftraege
      // des Kontos mit - also auch den Umsatz-Abruf per DKKKU.
      // In dem Fall lassen wir den Saldo-Abruf daher weg.
      if (support != null && !isSaldoSupported(k))
        Logger.info("balance job (HKSAL) not available for credit card account, skipping");
      else
        jobs.add(new HBCISaldoJob(k));
    }
    if (o.getSyncKontoauszuege() || (forceUmsatz != null && forceUmsatz.booleanValue()))
    {
      if (support != null)
      {
        TypedProperties bpd = support.getBpd();
        int timeRange = bpd != null ? bpd.getInt("timerange",0) : 0;
        boolean canMaxEntries = bpd != null && bpd.getBoolean("canmaxentries",false);
        Integer maxEntries = canMaxEntries ? Integer.valueOf(HBCIKreditkartenUmsatzJob.DEFAULT_MAX_ENTRIES) : null;
        jobs.add(new HBCIKreditkartenUmsatzJob(k,timeRange,maxEntries));
      }
      else
      {
        jobs.add(new HBCIUmsatzJob(k));
      }
    }

    return jobs.toArray(new AbstractHBCIJob[0]);
  }

  private static Support getDkkkuSupport(Konto konto) throws RemoteException
  {
    if (!isCreditCardAccount(konto))
      return null;

    Support support = BPDUtil.getSupport(konto,Query.KreditkartenUmsatz);
    return support != null && support.isSupported() ? support : null;
  }

  /**
   * Prueft, ob der regulaere Saldo-Abruf per HKSAL fuer das Konto moeglich ist.
   * @param konto das Konto.
   * @return true, wenn der Saldo-Abruf laut BPD und UPD unterstuetzt wird und
   * das Konto die dafuer noetigen Angaben besitzt.
   * @throws RemoteException
   */
  private static boolean isSaldoSupported(Konto konto) throws RemoteException
  {
    Support support = BPDUtil.getSupport(konto,Query.Saldo);
    if (support == null || !support.isSupported())
      return false;

    // Die UPD treffen nicht bei allen Banken eine Aussage ("UPA.usage = 1"). Daher
    // pruefen wir zusaetzlich, ob sich der Auftrag ueberhaupt erzeugen laesst:
    // HBCI4Java verwendet die hoechste Segment-Version aus den BPD und verlangt
    // ab HKSAL 7 zwingend IBAN und BIC. Bis HKSAL 6 genuegen BLZ und Kontonummer.
    Integer version = support.getMaxVersion();
    if (version == null || version.intValue() < SALDO_VERSION_SEPA)
      return true;

    String iban = konto.getIban();
    String bic  = konto.getBic();
    return iban != null && !iban.isBlank() && bic != null && !bic.isBlank();
  }

  private static boolean isCreditCardAccount(Konto konto) throws RemoteException
  {
    if (konto == null)
      return false;

    KontoType type = KontoType.find(konto.getAccountType());
    if (type == KontoType.KREDITKARTE)
      return true;

    // Einige Institute liefern fuer Kartenkonten keinen Kontotyp. Eine
    // Kartennummer hat mindestens 12 Stellen, nationale Kontonummern hoechstens 10.
    String number = konto.getKontonummer();
    if (number == null)
      return false;
    number = number.replace(" ","").replace("-","");
    return number.matches("[0-9]{12,19}");
  }

}
