package net.bigtai.server.utils;

import java.util.Comparator;
import java.util.List;

import net.bigtai.core.UTXO;

public class UtilSort {

	public void sortUTXO(List<UTXO> ulist) {
		ulist.sort(new SortbyUTXO());

	}

	public static  class SortbyUTXO implements Comparator<UTXO> {

		public int compare(UTXO a, UTXO b) {
			return Long.compare(b.getTime(), a.getTime());
		}
	}


}
