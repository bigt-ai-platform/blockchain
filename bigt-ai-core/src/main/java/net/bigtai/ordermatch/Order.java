/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.ordermatch;

import java.math.BigInteger;

public class Order {

    private PriceLevel level;

    private String id;

    private BigInteger remainingQuantity;

    public Order(PriceLevel level, String id, BigInteger size) {
        this.level = level;

        this.id = id;

        this.remainingQuantity = size;
    }

    public PriceLevel getLevel() {
        return level;
    }

    public String getId() {
        return id;
    }

    public BigInteger getRemainingQuantity() {
        return remainingQuantity;
    }

    public void reduce(BigInteger quantity) {
        remainingQuantity = remainingQuantity.subtract(quantity);
    }

    public void resize(BigInteger size) {
        remainingQuantity = size;
    }

}
